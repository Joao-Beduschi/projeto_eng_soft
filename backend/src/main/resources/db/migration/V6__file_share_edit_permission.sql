ALTER TABLE file_shares
    DROP CONSTRAINT valid_share_permission,
    ADD CONSTRAINT valid_share_permission
        CHECK (permission IN ('VIEW', 'EDIT'));
