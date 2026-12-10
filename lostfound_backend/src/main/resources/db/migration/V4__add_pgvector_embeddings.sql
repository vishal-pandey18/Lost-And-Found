-- Enable pgvector extension for semantic similarity search
CREATE EXTENSION IF NOT EXISTS vector;

-- Store 768-dimensional normalized embeddings for items and keyword subscriptions
ALTER TABLE items
    ADD COLUMN embedding vector(768);

ALTER TABLE user_subscriptions
    ADD COLUMN embedding vector(768);

-- HNSW indexes speed up cosine-distance nearest-neighbor queries (<=>)
CREATE INDEX idx_items_embedding_hnsw
    ON items USING hnsw (embedding vector_cosine_ops)
    WHERE is_deleted = FALSE AND embedding IS NOT NULL;

CREATE INDEX idx_subscriptions_embedding_hnsw
    ON user_subscriptions USING hnsw (embedding vector_cosine_ops)
    WHERE embedding IS NOT NULL;
