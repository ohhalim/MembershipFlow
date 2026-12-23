UPDATE membership_course SET region = '경기'
WHERE region = '서울' AND name IN ('레이크사이드', '태광', '뉴코리아', '비에이비스타무기명(30000)');

UPDATE membership_course SET region = '충남' WHERE region = '서울' AND name = '도고';

UPDATE membership_course SET region = '충북'
WHERE (region = '서울' AND name = '천룡(7000)')
   OR (region = '경기' AND name = '아난티중앙가족(舊.에머슨)');

UPDATE membership_course SET region = '세종' WHERE region = '경기' AND name = '세종에머슨(10000)';

UPDATE membership_course SET region = '경남'
WHERE (region = '부산' AND name = '정산(32000)')
   OR (region = '대구' AND name = '힐마루(15000)');

UPDATE membership_course SET region = '경북'
WHERE region = '대구' AND name IN ('대구', '해내다(23000)');

UPDATE subscription_plan SET description = '목표가 알림 + 차트 전체 기간 + 찜 무제한'
WHERE code IN ('MONTHLY', 'ANNUAL') AND description = '실시간 알림 + 차트 전체 기간 + 찜 무제한';
