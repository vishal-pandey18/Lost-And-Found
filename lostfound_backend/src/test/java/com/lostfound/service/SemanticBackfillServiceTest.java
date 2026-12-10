package com.lostfound.service;

import com.lostfound.config.EmbeddingProperties;
import com.lostfound.entity.Category;
import com.lostfound.entity.Item;
import com.lostfound.entity.UserSubscription;
import com.lostfound.repository.ItemRepository;
import com.lostfound.repository.UserSubscriptionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SemanticBackfillServiceTest {

    @Mock private ItemRepository itemRepository;
    @Mock private UserSubscriptionRepository subscriptionRepository;
    @Mock private EmbeddingService embeddingService;

    private EmbeddingProperties properties;
    private SemanticBackfillService backfillService;

    @BeforeEach
    void setUp() {
        properties = new EmbeddingProperties();
        properties.getBackfill().setBatchSize(2);
        properties.getBackfill().setMaxPerRun(10);
        properties.getBackfill().setDelayMs(0L);

        TransactionTemplate txTemplate = new TransactionTemplate() {
            @Override
            public <T> T execute(TransactionCallback<T> action) {
                TransactionStatus status = new SimpleTransactionStatus();
                return action.doInTransaction(status);
            }
        };

        backfillService = new SemanticBackfillService(
                itemRepository,
                subscriptionRepository,
                embeddingService,
                properties,
                txTemplate
        );
    }

    @Test
    void returnsProviderDisabledWhenEmbeddingServiceIsNotEnabled() {
        when(embeddingService.isEnabled()).thenReturn(false);

        SemanticBackfillService.BackfillResult result = backfillService.backfillMissingEmbeddings();

        assertThat(result.providerEnabled()).isFalse();
        assertThat(result.itemsIndexed()).isZero();
        assertThat(result.subscriptionsIndexed()).isZero();
        verify(itemRepository, never()).findFirstItemsWithoutEmbedding(anyInt());
    }

    @Test
    void paginatesItemsAndSubscriptionsAcrossMultipleBatchesUsingCursors() {
        when(embeddingService.isEnabled()).thenReturn(true);

        LocalDateTime t1 = LocalDateTime.of(2026, 12, 1, 10, 0);
        LocalDateTime t2 = LocalDateTime.of(2026, 12, 1, 9, 0);
        LocalDateTime t3 = LocalDateTime.of(2026, 12, 1, 8, 0);

        Item item1 = item(t1, "Black wallet");
        Item item2 = item(t2, "Silver keys");
        Item item3 = item(t3, "Blue backpack");

        when(itemRepository.findFirstItemsWithoutEmbedding(2)).thenReturn(List.of(item1, item2));
        when(itemRepository.findItemsWithoutEmbeddingAfter(t2, item2.getId(), 2)).thenReturn(List.of(item3));
        when(embeddingService.embedItemAsPgVector(any(Item.class))).thenReturn(Optional.of("[0.1,0.2]"));

        UserSubscription sub1 = UserSubscription.builder().id(10L).keyword("wallet").build();
        when(subscriptionRepository.findSubscriptionsWithoutEmbeddingAfter(0L, 2)).thenReturn(List.of(sub1));
        when(embeddingService.embedDocumentAsPgVector("wallet")).thenReturn(Optional.of("[0.3,0.4]"));

        SemanticBackfillService.BackfillResult result = backfillService.backfillMissingEmbeddings();

        assertThat(result.providerEnabled()).isTrue();
        assertThat(result.alreadyRunning()).isFalse();
        assertThat(result.itemsIndexed()).isEqualTo(3);
        assertThat(result.subscriptionsIndexed()).isEqualTo(1);

        verify(itemRepository).updateEmbedding(item1.getId(), "[0.1,0.2]");
        verify(itemRepository).updateEmbedding(item2.getId(), "[0.1,0.2]");
        verify(itemRepository).updateEmbedding(item3.getId(), "[0.1,0.2]");
        verify(subscriptionRepository).updateEmbedding(10L, "[0.3,0.4]");
    }

    @Test
    void respectsMaxPerRunBudgetAcrossItemsAndSubscriptions() {
        properties.getBackfill().setBatchSize(2);
        properties.getBackfill().setMaxPerRun(2);
        when(embeddingService.isEnabled()).thenReturn(true);

        Item item1 = item(LocalDateTime.now(), "Item 1");
        Item item2 = item(LocalDateTime.now().minusMinutes(1), "Item 2");

        when(itemRepository.findFirstItemsWithoutEmbedding(2)).thenReturn(List.of(item1, item2));
        when(embeddingService.embedItemAsPgVector(any(Item.class))).thenReturn(Optional.of("[0.1,0.2]"));

        SemanticBackfillService.BackfillResult result = backfillService.backfillMissingEmbeddings();

        assertThat(result.itemsIndexed()).isEqualTo(2);
        assertThat(result.subscriptionsIndexed()).isZero();
        verify(itemRepository, never()).findItemsWithoutEmbeddingAfter(any(), any(), anyInt());
        verify(subscriptionRepository, never()).findSubscriptionsWithoutEmbeddingAfter(anyLong(), anyInt());
    }

    @Test
    void stopsEarlyAfterConsecutiveFailuresWithoutInfiniteLoop() {
        properties.getBackfill().setBatchSize(2);
        properties.getBackfill().setMaxPerRun(10);
        when(embeddingService.isEnabled()).thenReturn(true);

        LocalDateTime t1 = LocalDateTime.now();
        LocalDateTime t2 = t1.minusMinutes(1);
        LocalDateTime t3 = t1.minusMinutes(2);
        LocalDateTime t4 = t1.minusMinutes(3);

        Item i1 = item(t1, "Failing 1");
        Item i2 = item(t2, "Failing 2");
        Item i3 = item(t3, "Failing 3");
        Item i4 = item(t4, "Failing 4");

        when(itemRepository.findFirstItemsWithoutEmbedding(2)).thenReturn(List.of(i1, i2));
        when(itemRepository.findItemsWithoutEmbeddingAfter(t2, i2.getId(), 2)).thenReturn(List.of(i3, i4));
        when(embeddingService.embedItemAsPgVector(any(Item.class))).thenReturn(Optional.empty());
        when(subscriptionRepository.findSubscriptionsWithoutEmbeddingAfter(0L, 2)).thenReturn(List.of());

        SemanticBackfillService.BackfillResult result = backfillService.backfillMissingEmbeddings();

        assertThat(result.itemsIndexed()).isZero();
        verify(embeddingService, times(3)).embedItemAsPgVector(any(Item.class));
        verify(itemRepository, never()).updateEmbedding(any(), any());
    }

    @Test
    void skipsOverlappingTriggerWhileBackfillIsAlreadyRunning() throws Exception {
        when(embeddingService.isEnabled()).thenReturn(true);
        Item item1 = item(LocalDateTime.now(), "Slow item");
        when(itemRepository.findFirstItemsWithoutEmbedding(2)).thenReturn(List.of(item1));
        when(subscriptionRepository.findSubscriptionsWithoutEmbeddingAfter(0L, 2)).thenReturn(List.of());

        CountDownLatch enteredEmbed = new CountDownLatch(1);
        CountDownLatch allowFinish = new CountDownLatch(1);
        when(embeddingService.embedItemAsPgVector(item1)).thenAnswer(inv -> {
            enteredEmbed.countDown();
            allowFinish.await(5, TimeUnit.SECONDS);
            return Optional.of("[0.1,0.2]");
        });

        var executor = Executors.newSingleThreadExecutor();
        try {
            Future<SemanticBackfillService.BackfillResult> firstRun =
                    executor.submit(() -> backfillService.backfillMissingEmbeddings());

            assertThat(enteredEmbed.await(5, TimeUnit.SECONDS)).isTrue();

            SemanticBackfillService.BackfillResult overlapping = backfillService.backfillMissingEmbeddings();
            assertThat(overlapping.alreadyRunning()).isTrue();
            assertThat(overlapping.itemsIndexed()).isZero();

            allowFinish.countDown();
            SemanticBackfillService.BackfillResult completed = firstRun.get(5, TimeUnit.SECONDS);
            assertThat(completed.alreadyRunning()).isFalse();
            assertThat(completed.itemsIndexed()).isEqualTo(1);
        } finally {
            executor.shutdownNow();
        }
    }

    private static Item item(LocalDateTime createdAt, String title) {
        return Item.builder()
                .id(UUID.randomUUID())
                .title(title)
                .category(Category.builder().id(1).name("Other").build())
                .createdAt(createdAt)
                .build();
    }
}
