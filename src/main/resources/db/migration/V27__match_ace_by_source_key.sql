ALTER TABLE crawl_source
    ADD COLUMN match_by_source_key BOOLEAN NOT NULL DEFAULT FALSE AFTER allow_new_courses;

UPDATE crawl_source SET match_by_source_key = TRUE WHERE name = '에이스회원권';

INSERT INTO course_alias (alias_name, canonical_name, membership_type) VALUES
    ('중부', '더시에나서울', NULL);
