package com.lostfound.repository;

import com.lostfound.entity.Item;
import com.lostfound.entity.enums.ItemStatus;
import com.lostfound.entity.enums.ItemType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

public interface ItemRepository extends JpaRepository<Item, UUID> {

    interface SemanticItemHit {
        UUID getId();
        Double getSimilarity();
    }

    @Query("""
            SELECT i FROM Item i
            WHERE i.deleted = false
            AND (:itemType IS NULL OR i.itemType = :itemType)
            AND (:status IS NULL OR i.status = :status)
            AND (:categoryId IS NULL OR i.category.id = :categoryId)
            ORDER BY i.createdAt DESC
            """)
    Page<Item> search(
            @Param("itemType") ItemType itemType,
            @Param("status") ItemStatus status,
            @Param("categoryId") Integer categoryId,
            Pageable pageable
    );

    @Query("""
            SELECT i FROM Item i
            WHERE i.deleted = false
            AND (:itemType IS NULL OR i.itemType = :itemType)
            AND (:status IS NULL OR i.status = :status)
            AND (:categoryId IS NULL OR i.category.id = :categoryId)
            AND (
                LOWER(i.title) LIKE LOWER(CONCAT('%', :keyword, '%'))
                OR LOWER(COALESCE(i.description, '')) LIKE LOWER(CONCAT('%', :keyword, '%'))
                OR LOWER(COALESCE(i.location, '')) LIKE LOWER(CONCAT('%', :keyword, '%'))
                OR LOWER(i.category.name) LIKE LOWER(CONCAT('%', :keyword, '%'))
            )
            ORDER BY i.createdAt DESC
            """)
    Page<Item> searchByKeyword(
            @Param("itemType") ItemType itemType,
            @Param("status") ItemStatus status,
            @Param("categoryId") Integer categoryId,
            @Param("keyword") String keyword,
            Pageable pageable
    );

    @Query(
            value = """
                    SELECT i.id AS id,
                           (1.0 - (i.embedding <=> CAST(:queryEmbedding AS vector))) AS similarity
                    FROM items i
                    WHERE i.is_deleted = false
                      AND i.embedding IS NOT NULL
                      AND (CAST(:itemType AS TEXT) IS NULL OR i.item_type = CAST(:itemType AS TEXT))
                      AND (CAST(:status AS TEXT) IS NULL OR i.status = CAST(:status AS TEXT))
                      AND (CAST(:categoryId AS INTEGER) IS NULL OR i.category_id = CAST(:categoryId AS INTEGER))
                      AND (1.0 - (i.embedding <=> CAST(:queryEmbedding AS vector))) >= :minSimilarity
                    ORDER BY (i.embedding <=> CAST(:queryEmbedding AS vector)) ASC, i.created_at DESC
                    """,
            countQuery = """
                    SELECT COUNT(*)
                    FROM items i
                    WHERE i.is_deleted = false
                      AND i.embedding IS NOT NULL
                      AND (CAST(:itemType AS TEXT) IS NULL OR i.item_type = CAST(:itemType AS TEXT))
                      AND (CAST(:status AS TEXT) IS NULL OR i.status = CAST(:status AS TEXT))
                      AND (CAST(:categoryId AS INTEGER) IS NULL OR i.category_id = CAST(:categoryId AS INTEGER))
                      AND (1.0 - (i.embedding <=> CAST(:queryEmbedding AS vector))) >= :minSimilarity
                    """,
            nativeQuery = true
    )
    Page<SemanticItemHit> semanticSearch(
            @Param("itemType") String itemType,
            @Param("status") String status,
            @Param("categoryId") Integer categoryId,
            @Param("queryEmbedding") String queryEmbedding,
            @Param("minSimilarity") double minSimilarity,
            Pageable pageable
    );

    @Query("""
            SELECT DISTINCT i FROM Item i
            JOIN FETCH i.category
            JOIN FETCH i.reportedBy
            LEFT JOIN FETCH i.images
            WHERE i.id IN :ids AND i.deleted = false
            """)
    List<Item> findAllWithDetailsByIdIn(@Param("ids") List<UUID> ids);

    @Modifying
    @Query(value = "UPDATE items SET embedding = CAST(:embedding AS vector) WHERE id = :id", nativeQuery = true)
    void updateEmbedding(@Param("id") UUID id, @Param("embedding") String embedding);

    @Query(
            value = """
                    SELECT i.*
                    FROM items i
                    WHERE i.is_deleted = false
                      AND i.item_type = 'LOST'
                      AND i.status = 'OPEN'
                      AND i.category_id = :categoryId
                      AND i.embedding IS NOT NULL
                      AND (1.0 - (i.embedding <=> CAST(:embedding AS vector))) >= :minSimilarity
                    ORDER BY (i.embedding <=> CAST(:embedding AS vector)) ASC
                    LIMIT :limit
                    """,
            nativeQuery = true
    )
    List<Item> findSemanticMatchingLostItems(
            @Param("categoryId") Integer categoryId,
            @Param("embedding") String embedding,
            @Param("minSimilarity") double minSimilarity,
            @Param("limit") int limit
    );

    @Query(
            value = """
                    SELECT i.*
                    FROM items i
                    WHERE i.is_deleted = false
                      AND i.embedding IS NULL
                    ORDER BY i.created_at DESC, i.id DESC
                    LIMIT :limit
                    """,
            nativeQuery = true
    )
    List<Item> findFirstItemsWithoutEmbedding(@Param("limit") int limit);

    @Query(
            value = """
                    SELECT i.*
                    FROM items i
                    WHERE i.is_deleted = false
                      AND i.embedding IS NULL
                      AND (i.created_at, i.id) < (:cursorCreatedAt, :cursorId)
                    ORDER BY i.created_at DESC, i.id DESC
                    LIMIT :limit
                    """,
            nativeQuery = true
    )
    List<Item> findItemsWithoutEmbeddingAfter(
            @Param("cursorCreatedAt") LocalDateTime cursorCreatedAt,
            @Param("cursorId") UUID cursorId,
            @Param("limit") int limit
    );

    // Fallback matching query when embeddings are unavailable
    @Query("""
            SELECT i FROM Item i
            WHERE i.deleted = false
            AND i.itemType = com.lostfound.entity.enums.ItemType.LOST
            AND i.status = com.lostfound.entity.enums.ItemStatus.OPEN
            AND i.category.id = :categoryId
            AND (LOWER(i.title) LIKE LOWER(CONCAT('%', :keyword, '%'))
                 OR LOWER(COALESCE(i.description, '')) LIKE LOWER(CONCAT('%', :keyword, '%')))
            """)
    List<Item> findMatchingLostItems(
            @Param("categoryId") Integer categoryId,
            @Param("keyword") String keyword
    );
}
