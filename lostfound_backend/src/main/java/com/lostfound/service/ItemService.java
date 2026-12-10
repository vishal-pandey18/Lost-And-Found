package com.lostfound.service;

import com.lostfound.config.EmbeddingProperties;
import com.lostfound.dto.request.ItemCreateRequest;
import com.lostfound.dto.request.ItemUpdateRequest;
import com.lostfound.dto.response.ItemResponse;
import com.lostfound.entity.Category;
import com.lostfound.entity.Item;
import com.lostfound.entity.ItemImage;
import com.lostfound.entity.User;
import com.lostfound.entity.enums.ItemStatus;
import com.lostfound.entity.enums.ItemType;
import com.lostfound.entity.enums.Role;
import com.lostfound.exception.ResourceNotFoundException;
import com.lostfound.exception.UnauthorizedActionException;
import com.lostfound.repository.CategoryRepository;
import com.lostfound.repository.ItemRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class ItemService {

    private final ItemRepository itemRepository;
    private final CategoryRepository categoryRepository;
    private final FileStorageService fileStorageService;
    private final NotificationService notificationService;
    private final EmbeddingService embeddingService;
    private final EmbeddingProperties embeddingProperties;

    @Transactional
    public ItemResponse createItem(ItemCreateRequest request, User currentUser) {
        Category category = categoryRepository.findById(request.categoryId())
                .orElseThrow(() -> new ResourceNotFoundException("Category not found: " + request.categoryId()));

        Item item = Item.builder()
                .title(request.title())
                .description(request.description())
                .category(category)
                .itemType(request.itemType())
                .status(ItemStatus.OPEN)
                .location(request.location())
                .latitude(request.latitude())
                .longitude(request.longitude())
                .eventDate(request.eventDate())
                .reportedBy(currentUser)
                .build();

        Item saved = itemRepository.save(item);
        log.info("User {} reported {} item {}", currentUser.getId(), saved.getItemType(), saved.getId());

        embeddingService.embedItemAsPgVector(saved).ifPresent(vectorLiteral -> {
            itemRepository.updateEmbedding(saved.getId(), vectorLiteral);
            saved.setPendingEmbeddingLiteral(vectorLiteral);
        });

        if (saved.getItemType() == ItemType.FOUND) {
            notificationService.notifyMatchesForFoundItem(saved);
        }

        return ItemResponse.from(saved);
    }

    @Transactional(readOnly = true)
    public Page<ItemResponse> searchItems(ItemType itemType, ItemStatus status, Integer categoryId, Pageable pageable) {
        return searchItems(itemType, status, categoryId, null, pageable);
    }

    @Transactional(readOnly = true)
    public Page<ItemResponse> searchItems(
            ItemType itemType,
            ItemStatus status,
            Integer categoryId,
            String query,
            Pageable pageable
    ) {
        if (query == null || query.isBlank()) {
            return itemRepository.search(itemType, status, categoryId, pageable)
                    .map(ItemResponse::from);
        }

        String trimmed = query.trim();
        Optional<String> queryEmbedding = embeddingService.embedQueryAsPgVector(trimmed);
        if (queryEmbedding.isEmpty()) {
            log.warn("Semantic embedding unavailable for query '{}'; falling back to keyword search", trimmed);
            return itemRepository.searchByKeyword(itemType, status, categoryId, trimmed, pageable)
                    .map(ItemResponse::from);
        }

        Pageable unsortedPage = PageRequest.of(pageable.getPageNumber(), pageable.getPageSize());
        Page<ItemRepository.SemanticItemHit> hits = itemRepository.semanticSearch(
                itemType != null ? itemType.name() : null,
                status != null ? status.name() : null,
                categoryId,
                queryEmbedding.get(),
                embeddingProperties.getSimilarityThreshold(),
                unsortedPage
        );

        if (hits.isEmpty()) {
            return Page.empty(pageable);
        }

        List<UUID> orderedIds = hits.getContent().stream()
                .map(ItemRepository.SemanticItemHit::getId)
                .toList();

        Map<UUID, Item> itemsById = itemRepository.findAllWithDetailsByIdIn(orderedIds).stream()
                .collect(Collectors.toMap(Item::getId, Function.identity()));

        List<ItemResponse> responses = hits.getContent().stream()
                .map(hit -> {
                    Item item = itemsById.get(hit.getId());
                    if (item == null) {
                        return null;
                    }
                    Double similarity = hit.getSimilarity() != null
                            ? Math.round(hit.getSimilarity() * 1000.0) / 1000.0
                            : null;
                    return ItemResponse.from(item, similarity);
                })
                .filter(Objects::nonNull)
                .toList();

        return new PageImpl<>(responses, pageable, hits.getTotalElements());
    }

    @Transactional(readOnly = true)
    public ItemResponse getItemById(UUID id) {
        return ItemResponse.from(findActiveItemOrThrow(id));
    }

    @Transactional
    public ItemResponse updateItem(UUID id, ItemUpdateRequest request, User currentUser) {
        Item item = findActiveItemOrThrow(id);
        assertOwnerOrAdmin(item, currentUser);

        boolean semanticContentChanged = false;

        if (request.title() != null) {
            item.setTitle(request.title());
            semanticContentChanged = true;
        }
        if (request.description() != null) {
            item.setDescription(request.description());
            semanticContentChanged = true;
        }
        if (request.status() != null) item.setStatus(request.status());
        if (request.location() != null) {
            item.setLocation(request.location());
            semanticContentChanged = true;
        }
        if (request.latitude() != null) item.setLatitude(request.latitude());
        if (request.longitude() != null) item.setLongitude(request.longitude());
        if (request.eventDate() != null) item.setEventDate(request.eventDate());

        if (request.categoryId() != null) {
            Category category = categoryRepository.findById(request.categoryId())
                    .orElseThrow(() -> new ResourceNotFoundException("Category not found: " + request.categoryId()));
            item.setCategory(category);
            semanticContentChanged = true;
        }

        if (semanticContentChanged) {
            embeddingService.embedItemAsPgVector(item).ifPresent(vectorLiteral ->
                    itemRepository.updateEmbedding(item.getId(), vectorLiteral)
            );
        }

        return ItemResponse.from(item);
    }

    @Transactional
    public void deleteItem(UUID id, User currentUser) {
        Item item = findActiveItemOrThrow(id);
        assertOwnerOrAdmin(item, currentUser);
        item.setDeleted(true);
        log.info("Item {} soft-deleted by user {}", id, currentUser.getId());
    }

    @Transactional
    public ItemResponse addImage(UUID itemId, MultipartFile file, User currentUser) {
        Item item = findActiveItemOrThrow(itemId);
        assertOwnerOrAdmin(item, currentUser);

        String imageUrl = fileStorageService.store(file);
        item.addImage(ItemImage.builder().imageUrl(imageUrl).build());

        return ItemResponse.from(item);
    }

    private Item findActiveItemOrThrow(UUID id) {
        Item item = itemRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Item not found: " + id));
        if (item.isDeleted()) {
            throw new ResourceNotFoundException("Item not found: " + id);
        }
        return item;
    }

    private void assertOwnerOrAdmin(Item item, User currentUser) {
        boolean isOwner = item.getReportedBy().getId().equals(currentUser.getId());
        boolean isAdmin = currentUser.getRole() == Role.ADMIN;
        if (!isOwner && !isAdmin) {
            throw new UnauthorizedActionException("You do not have permission to modify this item");
        }
    }
}
