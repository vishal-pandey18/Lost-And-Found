package com.lostfound.repository;

import com.lostfound.entity.UserSubscription;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.UUID;

public interface UserSubscriptionRepository extends JpaRepository<UserSubscription, Long> {

    List<UserSubscription> findByUserId(UUID userId);

    // Subscriptions that could match a found item: either the category matches,
    // or the subscription is category-agnostic (keyword-only).
    @Query("""
            SELECT s FROM UserSubscription s
            WHERE s.category IS NULL OR s.category.id = :categoryId
            """)
    List<UserSubscription> findPotentialMatches(@Param("categoryId") Integer categoryId);

    @Modifying
    @Query(value = "UPDATE user_subscriptions SET embedding = CAST(:embedding AS vector) WHERE id = :id", nativeQuery = true)
    void updateEmbedding(@Param("id") Long id, @Param("embedding") String embedding);

    @Query(
            value = """
                    SELECT s.*
                    FROM user_subscriptions s
                    WHERE (s.category_id IS NULL OR s.category_id = :categoryId)
                      AND (
                          s.keyword IS NULL OR BTRIM(s.keyword) = ''
                          OR (s.embedding IS NOT NULL AND (1.0 - (s.embedding <=> CAST(:embedding AS vector))) >= :minSimilarity)
                      )
                    """,
            nativeQuery = true
    )
    List<UserSubscription> findSemanticMatchingSubscriptions(
            @Param("categoryId") Integer categoryId,
            @Param("embedding") String embedding,
            @Param("minSimilarity") double minSimilarity
    );

    @Query(
            value = """
                    SELECT s.*
                    FROM user_subscriptions s
                    WHERE s.keyword IS NOT NULL
                      AND BTRIM(s.keyword) <> ''
                      AND s.embedding IS NULL
                      AND s.id > :lastId
                    ORDER BY s.id ASC
                    LIMIT :limit
                    """,
            nativeQuery = true
    )
    List<UserSubscription> findSubscriptionsWithoutEmbeddingAfter(
            @Param("lastId") long lastId,
            @Param("limit") int limit
    );
}
