package com.lostfound.service;

import com.lostfound.config.EmbeddingProperties;
import com.lostfound.dto.request.ItemCreateRequest;
import com.lostfound.dto.request.ItemUpdateRequest;
import com.lostfound.dto.response.ItemResponse;
import com.lostfound.entity.Category;
import com.lostfound.entity.Item;
import com.lostfound.entity.User;
import com.lostfound.entity.enums.ItemStatus;
import com.lostfound.entity.enums.ItemType;
import com.lostfound.entity.enums.Role;
import com.lostfound.exception.ResourceNotFoundException;
import com.lostfound.exception.UnauthorizedActionException;
import com.lostfound.repository.CategoryRepository;
import com.lostfound.repository.ItemRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ItemServiceTest {

    @Mock private ItemRepository itemRepository;
    @Mock private CategoryRepository categoryRepository;
    @Mock private FileStorageService fileStorageService;
    @Mock private NotificationService notificationService;
    @Mock private EmbeddingService embeddingService;
    @Spy private EmbeddingProperties embeddingProperties = new EmbeddingProperties();

    @InjectMocks private ItemService itemService;

    private User reporter;
    private Category category;

    @BeforeEach
    void setUp() {
        reporter = User.builder().id(UUID.randomUUID()).name("Asha").role(Role.USER).build();
        category = Category.builder().id(1).name("Electronics").build();
        when(embeddingService.embedItemAsPgVector(any())).thenReturn(Optional.empty());
        when(embeddingService.embedQueryAsPgVector(any())).thenReturn(Optional.empty());
    }

    @Test
    void reportingAFoundItemTriggersMatchNotificationsAndStoresEmbedding() {
        when(categoryRepository.findById(1)).thenReturn(Optional.of(category));
        when(itemRepository.save(any(Item.class))).thenAnswer(inv -> {
            Item i = inv.getArgument(0);
            i.setId(UUID.randomUUID());
            return i;
        });
        when(embeddingService.embedItemAsPgVector(any(Item.class))).thenReturn(Optional.of("[0.1,0.2]"));

        ItemResponse response = itemService.createItem(
                new ItemCreateRequest("Found black earphones", "Near the library",
                        1, ItemType.FOUND, "Library", null, null, null),
                reporter);

        assertThat(response.itemType()).isEqualTo(ItemType.FOUND);
        assertThat(response.status()).isEqualTo(ItemStatus.OPEN);
        verify(itemRepository).updateEmbedding(response.id(), "[0.1,0.2]");
        verify(notificationService).notifyMatchesForFoundItem(any(Item.class));
    }

    @Test
    void reportingALostItemDoesNotTriggerMatchNotifications() {
        when(categoryRepository.findById(1)).thenReturn(Optional.of(category));
        when(itemRepository.save(any(Item.class))).thenAnswer(inv -> {
            Item i = inv.getArgument(0);
            i.setId(UUID.randomUUID());
            return i;
        });

        itemService.createItem(
                new ItemCreateRequest("Lost my phone", "Silver, cracked screen",
                        1, ItemType.LOST, "Canteen", null, null, null),
                reporter);

        // Matching runs when a FOUND item appears, not when a LOST report is filed.
        verify(notificationService, never()).notifyMatchesForFoundItem(any());
    }

    @Test
    void semanticSearchRanksItemsByVectorSimilarity() {
        UUID firstId = UUID.randomUUID();
        UUID secondId = UUID.randomUUID();
        Item first = Item.builder()
                .id(firstId).title("Dark leather billfold").category(category)
                .itemType(ItemType.FOUND).status(ItemStatus.OPEN).reportedBy(reporter).build();
        Item second = Item.builder()
                .id(secondId).title("Card holder").category(category)
                .itemType(ItemType.FOUND).status(ItemStatus.OPEN).reportedBy(reporter).build();

        ItemRepository.SemanticItemHit hit1 = hit(firstId, 0.89234);
        ItemRepository.SemanticItemHit hit2 = hit(secondId, 0.71412);

        PageRequest pageable = PageRequest.of(0, 12);
        when(embeddingService.embedQueryAsPgVector("black wallet")).thenReturn(Optional.of("[0.5,0.5]"));
        when(itemRepository.semanticSearch(
                eq("FOUND"), eq("OPEN"), eq(1), eq("[0.5,0.5]"), anyDouble(), eq(pageable)))
                .thenReturn(new PageImpl<>(List.of(hit1, hit2), pageable, 2));
        // Return in reverse order to ensure ItemService preserves semantic ranking order
        when(itemRepository.findAllWithDetailsByIdIn(List.of(firstId, secondId)))
                .thenReturn(List.of(second, first));

        Page<ItemResponse> page = itemService.searchItems(
                ItemType.FOUND, ItemStatus.OPEN, 1, "  black wallet  ", pageable);

        assertThat(page.getContent()).hasSize(2);
        assertThat(page.getContent().get(0).id()).isEqualTo(firstId);
        assertThat(page.getContent().get(0).similarity()).isEqualTo(0.892);
        assertThat(page.getContent().get(1).id()).isEqualTo(secondId);
        assertThat(page.getContent().get(1).similarity()).isEqualTo(0.714);
    }

    @Test
    void searchFallsBackToKeywordWhenEmbeddingServiceUnavailable() {
        Item item = Item.builder()
                .id(UUID.randomUUID()).title("Black wallet").category(category)
                .itemType(ItemType.FOUND).status(ItemStatus.OPEN).reportedBy(reporter).build();
        PageRequest pageable = PageRequest.of(0, 12);

        when(embeddingService.embedQueryAsPgVector("wallet")).thenReturn(Optional.empty());
        when(itemRepository.searchByKeyword(null, null, null, "wallet", pageable))
                .thenReturn(new PageImpl<>(List.of(item), pageable, 1));

        Page<ItemResponse> page = itemService.searchItems(null, null, null, "wallet", pageable);

        assertThat(page.getContent()).hasSize(1);
        assertThat(page.getContent().get(0).similarity()).isNull();
        verify(itemRepository, never()).semanticSearch(any(), any(), any(), any(), anyDouble(), any());
    }

    @Test
    void updatingTitleRegeneratesEmbedding() {
        Item item = Item.builder()
                .id(UUID.randomUUID()).title("Wallet").category(category)
                .itemType(ItemType.FOUND).status(ItemStatus.OPEN).reportedBy(reporter).build();

        when(itemRepository.findById(item.getId())).thenReturn(Optional.of(item));
        when(embeddingService.embedItemAsPgVector(item)).thenReturn(Optional.of("[0.9,0.1]"));

        itemService.updateItem(item.getId(),
                new ItemUpdateRequest("Brown leather wallet", null, null, null, null, null, null, null),
                reporter);

        verify(itemRepository).updateEmbedding(item.getId(), "[0.9,0.1]");
    }

    @Test
    void creatingAnItemWithUnknownCategoryFails() {
        when(categoryRepository.findById(999)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> itemService.createItem(
                new ItemCreateRequest("Something", null, 999, ItemType.LOST, null, null, null, null),
                reporter))
                .isInstanceOf(ResourceNotFoundException.class)
                .hasMessageContaining("Category not found");
    }

    @Test
    void nonOwnerCannotUpdateSomeoneElsesItem() {
        User stranger = User.builder().id(UUID.randomUUID()).name("Stranger").role(Role.USER).build();
        Item item = Item.builder()
                .id(UUID.randomUUID()).title("Wallet").category(category)
                .itemType(ItemType.FOUND).status(ItemStatus.OPEN).reportedBy(reporter).build();

        when(itemRepository.findById(item.getId())).thenReturn(Optional.of(item));

        assertThatThrownBy(() -> itemService.updateItem(
                item.getId(),
                new ItemUpdateRequest("Hijacked title", null, null, null, null, null, null, null),
                stranger))
                .isInstanceOf(UnauthorizedActionException.class);

        assertThat(item.getTitle()).isEqualTo("Wallet");
    }

    @Test
    void adminCanUpdateAnyItem() {
        User admin = User.builder().id(UUID.randomUUID()).name("Admin").role(Role.ADMIN).build();
        Item item = Item.builder()
                .id(UUID.randomUUID()).title("Wallet").category(category)
                .itemType(ItemType.FOUND).status(ItemStatus.OPEN).reportedBy(reporter).build();

        when(itemRepository.findById(item.getId())).thenReturn(Optional.of(item));

        itemService.updateItem(item.getId(),
                new ItemUpdateRequest("Moderated title", null, null, null, null, null, null, null),
                admin);

        assertThat(item.getTitle()).isEqualTo("Moderated title");
    }

    @Test
    void deleteIsASoftDelete() {
        Item item = Item.builder()
                .id(UUID.randomUUID()).title("Wallet").category(category)
                .itemType(ItemType.FOUND).status(ItemStatus.OPEN).reportedBy(reporter).build();

        when(itemRepository.findById(item.getId())).thenReturn(Optional.of(item));

        itemService.deleteItem(item.getId(), reporter);

        assertThat(item.isDeleted()).isTrue();
        verify(itemRepository, never()).delete(any(Item.class));
    }

    @Test
    void softDeletedItemsAreTreatedAsMissing() {
        Item item = Item.builder()
                .id(UUID.randomUUID()).title("Gone").category(category)
                .itemType(ItemType.FOUND).status(ItemStatus.OPEN).reportedBy(reporter)
                .deleted(true).build();

        when(itemRepository.findById(item.getId())).thenReturn(Optional.of(item));

        assertThatThrownBy(() -> itemService.getItemById(item.getId()))
                .isInstanceOf(ResourceNotFoundException.class);
    }

    private static ItemRepository.SemanticItemHit hit(UUID id, double similarity) {
        return new ItemRepository.SemanticItemHit() {
            @Override
            public UUID getId() {
                return id;
            }

            @Override
            public Double getSimilarity() {
                return similarity;
            }
        };
    }
}
