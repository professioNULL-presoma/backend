ALTER TABLE uploads
    ADD COLUMN storage_bucket TEXT,
    ADD COLUMN object_url TEXT,
    ADD CONSTRAINT uploads_storage_location_pair
        CHECK ((storage_bucket IS NULL) = (object_url IS NULL));
