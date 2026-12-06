UPDATE course_alias
SET canonical_name = '안성베네스트'
WHERE alias_name = '안성베네스트- 나다CC 지분';

INSERT INTO course_alias (alias_name, canonical_name, membership_type) VALUES
    ('안성베네스트- 일반', '안성베네스트우대(13000)', 'PREFERRED');
