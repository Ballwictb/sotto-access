CREATE TABLE notification_preferences (
    issuer text NOT NULL,
    org_id text NOT NULL,
    user_id text NOT NULL,
    enabled_since timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (issuer, org_id, user_id),
    FOREIGN KEY (issuer, org_id) REFERENCES organisation_connections ON DELETE CASCADE
);
