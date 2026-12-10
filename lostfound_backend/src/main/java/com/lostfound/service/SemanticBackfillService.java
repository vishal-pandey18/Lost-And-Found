package com.lostfound.service;

import com.lostfound.config.EmbeddingProperties;
import com.lostfound.entity.Item;
import com.lostfound.entity.UserSubscription;
import com.lostfound.repository.ItemRepository;
import com.lostfound.repository.UserSubscriptionRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

@Slf4j
@Service
@RequiredArgsConstructor
public class SemanticBackfillService {

    private static final int MAX_CONSECUTIVE_FAILURES = 3;

    private final ItemRepository itemRepository;
    private final UserSubscriptionRepository subscriptionRepository;
    private final EmbeddingService embeddingService;
    private final EmbeddingProperties embeddingProperties;
    private final TransactionTemplate transactionTemplate;

    private final AtomicBoolean running = new AtomicBoolean(false);

    public record BackfillResult(
            int itemsIndexed,
            int subscriptionsIndexed,
            boolean providerEnabled,
            boolean alreadyRunning
    ) {}

    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        if (!embeddingProperties.isBackfillOnStartup() || !embeddingService.isEnabled()) {
            return;
        }
        CompletableFuture.runAsync(() -> {
            try {
                BackfillResult result = backfillMissingEmbeddings();
                if (result.itemsIndexed() > 0 || result.subscriptionsIndexed() > 0) {
                    log.info("Semantic startup backfill indexed {} item(s) and {} subscription(s)",
                            result.itemsIndexed(), result.subscriptionsIndexed());
                }
            } catch (Exception ex) {
                log.warn("Semantic startup backfill failed: {}", ex.getMessage());
            }
        });
    }

    public BackfillResult backfillMissingEmbeddings() {
        if (!embeddingService.isEnabled()) {
            return new BackfillResult(0, 0, false, false);
        }
        if (!running.compareAndSet(false, true)) {
            log.info("Semantic backfill already in progress; skipping overlapping trigger");
            return new BackfillResult(0, 0, true, true);
        }

        try {
            int batchSize = Math.max(1, embeddingProperties.getBackfill().getBatchSize());
            int remainingBudget = Math.max(0, embeddingProperties.getBackfill().getMaxPerRun());
            long delayMs = Math.max(0L, embeddingProperties.getBackfill().getDelayMs());

            int itemsIndexed = backfillItems(batchSize, remainingBudget, delayMs);
            remainingBudget = Math.max(0, remainingBudget - itemsIndexed);

            int subscriptionsIndexed = backfillSubscriptions(batchSize, remainingBudget, delayMs);

            return new BackfillResult(itemsIndexed, subscriptionsIndexed, true, false);
        } finally {
            running.set(false);
        }
    }

    private int backfillItems(int batchSize, int maxItems, long delayMs) {
        if (maxItems <= 0) {
            return 0;
        }

        int indexed = 0;
        int attempted = 0;
        int consecutiveFailures = 0;
        LocalDateTime cursorCreatedAt = null;
        UUID cursorId = null;

        while (attempted < maxItems) {
            int limit = Math.min(batchSize, maxItems - attempted);
            final LocalDateTime batchCreatedAt = cursorCreatedAt;
            final UUID batchId = cursorId;

            List<Item> batch = transactionTemplate.execute(status -> {
                List<Item> rows = (batchCreatedAt == null || batchId == null)
                        ? itemRepository.findFirstItemsWithoutEmbedding(limit)
                        : itemRepository.findItemsWithoutEmbeddingAfter(batchCreatedAt, batchId, limit);
                // Touch category while session is open so buildItemText can read category name safely
                rows.forEach(item -> {
                    if (item.getCategory() != null) {
                        item.getCategory().getName();
                    }
                });
                return rows;
            });

            if (batch == null || batch.isEmpty()) {
                break;
            }

            for (Item item : batch) {
                if (attempted > 0 && !pauseBetweenCalls(delayMs)) {
                    return indexed;
                }
                attempted++;

                var vectorOpt = embeddingService.embedItemAsPgVector(item);
                if (vectorOpt.isPresent()) {
                    String vector = vectorOpt.get();
                    transactionTemplate.executeWithoutResult(status ->
                            itemRepository.updateEmbedding(item.getId(), vector));
                    indexed++;
                    consecutiveFailures = 0;
                } else {
                    consecutiveFailures++;
                    if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
                        log.warn("Stopping item backfill early after {} consecutive embedding failures",
                                consecutiveFailures);
                        return indexed;
                    }
                }
            }

            Item last = batch.get(batch.size() - 1);
            cursorCreatedAt = last.getCreatedAt();
            cursorId = last.getId();

            if (cursorCreatedAt == null || cursorId == null || batch.size() < limit) {
                break;
            }
        }

        return indexed;
    }

    private int backfillSubscriptions(int batchSize, int maxSubscriptions, long delayMs) {
        if (maxSubscriptions <= 0) {
            return 0;
        }

        int indexed = 0;
        int attempted = 0;
        int consecutiveFailures = 0;
        long lastId = 0L;

        while (attempted < maxSubscriptions) {
            int limit = Math.min(batchSize, maxSubscriptions - attempted);
            final long cursorId = lastId;

            List<UserSubscription> batch = transactionTemplate.execute(status ->
                    subscriptionRepository.findSubscriptionsWithoutEmbeddingAfter(cursorId, limit));

            if (batch == null || batch.isEmpty()) {
                break;
            }

            for (UserSubscription sub : batch) {
                if (attempted > 0 && !pauseBetweenCalls(delayMs)) {
                    return indexed;
                }
                attempted++;

                var vectorOpt = embeddingService.embedDocumentAsPgVector(sub.getKeyword());
                if (vectorOpt.isPresent()) {
                    String vector = vectorOpt.get();
                    transactionTemplate.executeWithoutResult(status ->
                            subscriptionRepository.updateEmbedding(sub.getId(), vector));
                    indexed++;
                    consecutiveFailures = 0;
                } else {
                    consecutiveFailures++;
                    if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
                        log.warn("Stopping subscription backfill early after {} consecutive embedding failures",
                                consecutiveFailures);
                        return indexed;
                    }
                }
            }

            lastId = batch.get(batch.size() - 1).getId();
            if (batch.size() < limit) {
                break;
            }
        }

        return indexed;
    }

    private boolean pauseBetweenCalls(long delayMs) {
        if (delayMs <= 0) {
            return true;
        }
        try {
            Thread.sleep(delayMs);
            return true;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            log.warn("Semantic backfill interrupted while pacing API calls");
            return false;
        }
    }
}
