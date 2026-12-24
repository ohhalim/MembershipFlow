CREATE TEMPORARY TABLE course_merge (
    dup_id  BIGINT NOT NULL PRIMARY KEY,
    keep_id BIGINT NOT NULL
);

INSERT INTO course_merge (dup_id, keep_id)
SELECT d.id, k.id
FROM membership_course d
JOIN membership_course k ON k.course_type = d.course_type
WHERE d.course_type = 'GOLF' AND d.active = TRUE AND k.active = TRUE
  AND (d.name, d.membership_type, k.name, k.membership_type) IN (
    ('포천아도니스(18000)', 'REGULAR', '포천아도니스(일반-18000)', 'REGULAR'),
    ('여주주식', 'REGULAR', '여주주식(有)', 'REGULAR'),
    ('아난티중앙가족(舊에머슨)', 'FAMILY', '아난티중앙가족(舊.에머슨)', 'FAMILY'),
    ('아난티중앙개인(舊에머슨)', 'INDIVIDUAL', '아난티중앙개인(舊.에머슨)', 'INDIVIDUAL'),
    ('프리스틴밸리주중가족(6500)', 'WEEKDAY', '프리스틴주중가족(6500)', 'WEEKDAY'),
    ('샌드파인12000', 'REGULAR', '샌드파인(12000)', 'REGULAR'),
    ('수원주식', 'REGULAR', '수원주식(有)', 'REGULAR'),
    ('오펠(14,000)', 'REGULAR', '오펠(14000)', 'REGULAR'),
    ('청평마이다스(14,000)', 'REGULAR', '청평마이다스(14000)', 'REGULAR'),
    ('포라이즌(舊승주)', 'REGULAR', '포라이즌(舊.승주)', 'REGULAR'),
    ('김포시사이드', 'REGULAR', '김포', 'REGULAR'),
    ('김포시사이드', 'FEMALE', '김포', 'FEMALE'),
    ('캐슬렉스', 'REGULAR', '캐슬렉스서울', 'REGULAR'),
    ('캐슬렉스개인분담금', 'INDIVIDUAL', '캐슬렉스서울개인분담금', 'INDIVIDUAL'),
    ('비에이비스타-무기명(30000)', 'REGULAR', '비에이비스타무기명(30000)', 'REGULAR'),
    ('비에이비스타-무기명(50000)', 'REGULAR', '비에이비스타무기명(50000)', 'REGULAR'),
    ('비에이비스타-주중무기명(20000)', 'WEEKDAY', '비에이비스타주중무기명(20000)', 'WEEKDAY'),
    ('김포SEASIDE', 'REGULAR', '김포SEASIDE', 'MALE'),
    ('에버리스', 'REGULAR', '에버리스', 'PREFERRED'),
    ('여주', 'REGULAR', '여주', 'SHAREHOLDER')
  );

UPDATE price_history p
JOIN course_merge m ON m.dup_id = p.course_id
SET p.course_id = m.keep_id;

UPDATE course_source_mapping d
JOIN course_merge m ON m.dup_id = d.course_id
LEFT JOIN course_source_mapping k ON k.course_id = m.keep_id AND k.source_id = d.source_id
SET d.course_id = m.keep_id
WHERE k.id IS NULL;

UPDATE course_info d
JOIN course_merge m ON m.dup_id = d.course_id
LEFT JOIN course_info k ON k.course_id = m.keep_id
SET d.course_id = m.keep_id
WHERE k.id IS NULL;

CREATE TEMPORARY TABLE watchlist_merge (
    dup_id       BIGINT  NOT NULL PRIMARY KEY,
    keep_id      BIGINT  NOT NULL,
    target_price BIGINT  NULL,
    alert_yn     BOOLEAN NOT NULL
);

INSERT INTO watchlist_merge (dup_id, keep_id, target_price, alert_yn)
SELECT d.id, k.id,
       CASE
           WHEN d.alert_yn AND d.target_price IS NOT NULL AND k.alert_yn AND k.target_price IS NOT NULL
               THEN GREATEST(d.target_price, k.target_price)
           WHEN d.alert_yn AND d.target_price IS NOT NULL THEN d.target_price
           WHEN k.alert_yn AND k.target_price IS NOT NULL THEN k.target_price
           ELSE COALESCE(k.target_price, d.target_price)
       END,
       CASE
           WHEN d.target_price IS NULL AND k.target_price IS NULL THEN d.alert_yn OR k.alert_yn
           ELSE (d.alert_yn AND d.target_price IS NOT NULL) OR (k.alert_yn AND k.target_price IS NOT NULL)
       END
FROM course_merge m
JOIN watchlist d ON d.course_id = m.dup_id
JOIN watchlist k ON k.course_id = m.keep_id AND k.member_id = d.member_id;

UPDATE watchlist k
JOIN watchlist_merge w ON w.keep_id = k.id
SET k.target_price = w.target_price, k.alert_yn = w.alert_yn;

UPDATE alert_log a
JOIN watchlist_merge w ON w.dup_id = a.watchlist_id
SET a.watchlist_id = w.keep_id;

DELETE d
FROM watchlist d
JOIN watchlist_merge w ON w.dup_id = d.id;

UPDATE watchlist d
JOIN course_merge m ON m.dup_id = d.course_id
SET d.course_id = m.keep_id;

UPDATE membership_course k
JOIN course_merge m ON m.keep_id = k.id
JOIN membership_course d ON d.id = m.dup_id
SET k.latest_price = d.latest_price,
    k.latest_price_source = d.latest_price_source,
    k.latest_price_at = d.latest_price_at
WHERE d.latest_price_at IS NOT NULL
  AND (k.latest_price_at IS NULL OR d.latest_price_at > k.latest_price_at);

UPDATE membership_course d
JOIN course_merge m ON m.dup_id = d.id
SET d.active = FALSE;

DROP TEMPORARY TABLE watchlist_merge;
DROP TEMPORARY TABLE course_merge;

UPDATE course_alias SET canonical_name = '포천아도니스(일반-18000)'
WHERE alias_name = '포천아도니스-일반(분1.8억)' AND canonical_name = '포천아도니스(18000)';

UPDATE course_alias SET canonical_name = '여주주식(有)'
WHERE alias_name = 'YJC GC(구,여주CC)-주식' AND canonical_name = '여주주식';

UPDATE course_alias SET canonical_name = '아난티중앙가족(舊.에머슨)'
WHERE alias_name = '아난티중앙-가족분담금(구, 진천에머슨)' AND canonical_name = '아난티중앙가족(舊에머슨)';

UPDATE course_alias SET canonical_name = '아난티중앙개인(舊.에머슨)'
WHERE alias_name = '아난티중앙-개인분담금(구, 진천에머슨)' AND canonical_name = '아난티중앙개인(舊에머슨)';

UPDATE course_alias SET canonical_name = '프리스틴주중가족(6500)'
WHERE alias_name = '프리스틴밸리-주중가족' AND canonical_name = '프리스틴밸리주중가족(6500)';

INSERT INTO course_alias (alias_name, canonical_name, membership_type) VALUES
    ('포천아도니스(18000)', '포천아도니스(일반-18000)', 'REGULAR'),
    ('여주주식', '여주주식(有)', 'REGULAR'),
    ('아난티중앙가족(舊에머슨)', '아난티중앙가족(舊.에머슨)', 'FAMILY'),
    ('아난티중앙개인(舊에머슨)', '아난티중앙개인(舊.에머슨)', 'INDIVIDUAL'),
    ('프리스틴밸리주중가족(6500)', '프리스틴주중가족(6500)', 'WEEKDAY'),
    ('샌드파인12000', '샌드파인(12000)', 'REGULAR'),
    ('수원주식', '수원주식(有)', 'REGULAR'),
    ('오펠(14,000)', '오펠(14000)', 'REGULAR'),
    ('청평마이다스(14,000)', '청평마이다스(14000)', 'REGULAR'),
    ('포라이즌(舊승주)', '포라이즌(舊.승주)', 'REGULAR'),
    ('김포시사이드', '김포', NULL),
    ('캐슬렉스', '캐슬렉스서울', NULL),
    ('캐슬렉스개인분담금', '캐슬렉스서울개인분담금', 'INDIVIDUAL')
ON DUPLICATE KEY UPDATE canonical_name = course_alias.canonical_name;
