CREATE TABLE file_shares (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    file_id UUID NOT NULL REFERENCES files(id) ON DELETE CASCADE,
    recipient_user_id UUID NOT NULL REFERENCES users(id) ON DELETE RESTRICT,
    permission VARCHAR(20) NOT NULL DEFAULT 'VIEW',
    created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),

    CONSTRAINT unique_file_recipient
        UNIQUE (file_id, recipient_user_id),

    CONSTRAINT valid_share_permission
        CHECK (permission IN ('VIEW'))
);

CREATE INDEX idx_file_shares_file_created
    ON file_shares (file_id, created_at, id);

CREATE INDEX idx_file_shares_recipient_created
    ON file_shares (recipient_user_id, created_at DESC, id);

CREATE FUNCTION prevent_self_file_share() RETURNS trigger AS $$
BEGIN
    IF EXISTS (
        SELECT 1 FROM files f
        WHERE f.id = NEW.file_id AND f.owner_id = NEW.recipient_user_id
    ) THEN
        RAISE EXCEPTION 'file owner cannot share a file with themselves';
    END IF;
    RETURN NEW;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_prevent_self_file_share
    BEFORE INSERT OR UPDATE ON file_shares
    FOR EACH ROW EXECUTE FUNCTION prevent_self_file_share();
