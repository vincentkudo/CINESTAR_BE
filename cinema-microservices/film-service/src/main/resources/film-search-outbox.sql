CREATE SEQUENCE IF NOT EXISTS film_search_revision
^^^
CREATE TABLE IF NOT EXISTS film_search_outbox (
    film_id uuid PRIMARY KEY,
    revision bigint NOT NULL,
    queued_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    published_revision bigint NOT NULL DEFAULT 0,
    indexed_revision bigint NOT NULL DEFAULT 0
)
^^^
ALTER TABLE film_search_outbox ADD COLUMN IF NOT EXISTS published_at timestamptz NOT NULL DEFAULT clock_timestamp()
^^^
CREATE INDEX IF NOT EXISTS film_search_outbox_unpublished ON film_search_outbox (queued_at, film_id)
    WHERE revision > published_revision
^^^
CREATE INDEX IF NOT EXISTS film_search_outbox_pending ON film_search_outbox (queued_at)
    WHERE revision > indexed_revision
^^^
CREATE TABLE IF NOT EXISTS film_search_generation (
    index_name text PRIMARY KEY
)
^^^
CREATE OR REPLACE FUNCTION queue_film_search_document(target uuid) RETURNS void AS $$
BEGIN
    INSERT INTO film_search_outbox AS pending (film_id, revision)
    VALUES (target, nextval('film_search_revision'))
    ON CONFLICT (film_id) DO UPDATE
    SET revision = nextval('film_search_revision'),
        queued_at = CASE WHEN pending.indexed_revision < pending.revision THEN pending.queued_at
                         ELSE clock_timestamp() END;
END;
$$ LANGUAGE plpgsql
^^^
CREATE OR REPLACE FUNCTION queue_film_search_row() RETURNS trigger AS $$
BEGIN
    IF TG_OP <> 'INSERT' THEN PERFORM queue_film_search_document(OLD.id); END IF;
    IF TG_OP = 'INSERT' THEN PERFORM queue_film_search_document(NEW.id); END IF;
    RETURN NULL;
END;
$$ LANGUAGE plpgsql
^^^
CREATE OR REPLACE FUNCTION queue_film_search_link() RETURNS trigger AS $$
BEGIN
    IF TG_OP <> 'INSERT' THEN PERFORM queue_film_search_document(OLD.film_id); END IF;
    IF TG_OP <> 'DELETE' THEN PERFORM queue_film_search_document(NEW.film_id); END IF;
    RETURN NULL;
END;
$$ LANGUAGE plpgsql
^^^
CREATE OR REPLACE FUNCTION queue_film_search_relation() RETURNS trigger AS $$
BEGIN
    IF TG_TABLE_NAME = 'actors' THEN
        PERFORM queue_film_search_document(film_id) FROM film_actors_link
            WHERE actor_id = OLD.id ORDER BY film_id;
    ELSE
        PERFORM queue_film_search_document(film_id) FROM film_types_link
            WHERE film_type_id = OLD.id ORDER BY film_id;
    END IF;
    RETURN NULL;
END;
$$ LANGUAGE plpgsql
^^^
CREATE OR REPLACE TRIGGER films_queue_search AFTER INSERT OR UPDATE OR DELETE ON films
    FOR EACH ROW EXECUTE FUNCTION queue_film_search_row()
^^^
CREATE OR REPLACE TRIGGER film_actors_link_queue_search AFTER INSERT OR UPDATE OR DELETE ON film_actors_link
    FOR EACH ROW EXECUTE FUNCTION queue_film_search_link()
^^^
CREATE OR REPLACE TRIGGER film_types_link_queue_search AFTER INSERT OR UPDATE OR DELETE ON film_types_link
    FOR EACH ROW EXECUTE FUNCTION queue_film_search_link()
^^^
CREATE OR REPLACE TRIGGER film_actors_queue_search AFTER UPDATE ON actors
    FOR EACH ROW EXECUTE FUNCTION queue_film_search_relation()
^^^
CREATE OR REPLACE TRIGGER film_types_queue_search AFTER UPDATE ON film_types
    FOR EACH ROW EXECUTE FUNCTION queue_film_search_relation()
