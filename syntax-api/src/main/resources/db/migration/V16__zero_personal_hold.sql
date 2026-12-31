-- points is the personal hold, not the final charge (usage). Keep existing holds intact.
ALTER TABLE quota_request DROP CONSTRAINT quota_request_points_check,
    ADD CONSTRAINT quota_request_points_check CHECK (points >= 0);
