-- Only a successful check for an approved request can set this marker.
ALTER TABLE access_requests ADD COLUMN grant_absent_attempt uuid;
