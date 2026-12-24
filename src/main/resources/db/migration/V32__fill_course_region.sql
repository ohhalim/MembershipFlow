UPDATE membership_course SET region = '경기'
WHERE region IS NULL AND active = TRUE AND course_type = 'GOLF' AND name IN (
    '가평베네스트', '광릉9000', '광릉주중가족', '그린힐', '그린힐주중가족', '그린힐주중개인', '김포SEASIDE', '김포시사이드', '남촌', '뉴스프링빌',
    '뉴스프링빌(12000)', '뉴스프링빌주중가족', '뉴스프링빌주중가족(7000)', '뉴스프링빌주중개인', '뉴스프링빌주중개인(4500)', '더시에나서울',
    '더시에나서울주중가족', '덕평cc(H1CLUB)', '렉스필드', '렉스필드63000', '비에이비스타', '비에이비스타(10000)',
    '비에이비스타-무기명(30000)', '비에이비스타-무기명(50000)', '비에이비스타-주중무기명(20000)', '비에이비스타무기명(50000)',
    '비에이비스타주중(5500)', '비에이비스타주중무기명(20000)', '비전힐스(30000)', '비전힐스(42500)', '서원밸리', '서원밸리(18,000)',
    '서원밸리(25,000)', '수원', '수원주식', '수원주식(有)', '아시아나주중가족', '아시아나주중가족(3000)', '아시아나주중개인',
    '안성베네스트(13000)', '안성베네스트(15000)', '안성베네스트우대(13000)', '안성베네스트주중(2500)', '에이치원클럽(舊덕평)', '여주',
    '여주일반(기타)', '여주입회', '여주주식', '여주주식(有)', '은화삼주중(3000)', '은화삼주중(4000)', '은화삼주중(男-3000)', '이스트밸리',
    '이스트밸리(50000)', '이포', '이포주중(2800)', '자유', '지산노블', '지산주중(5500)', '지산하나로(10000)', '지산하나로(6000)',
    '지산하나로가족(6000)', '지산하나로부부(10000)', '청평마이다스(14,000)', '청평마이다스밸리', '청평마이다스주중(12500)',
    '청평마이다스주중(16500)', '캐슬렉스', '캐슬렉스가족분담금', '캐슬렉스개인분담금', '캐슬렉스서울', '캐슬렉스서울부부분담금', '포천아도니스',
    '포천아도니스(18000)', '프리스틴밸리', '프리스틴밸리주중가족(6500)', '프리스틴밸리주중개인(4500)', '프리스틴주중가족(6500)',
    '프리스틴주중개인(4000)', '플라자용인', '플라자용인복합주중(4800)', '플라자용인주중(3500)', '한림광릉주중가족', '한림광릉주중개인'
);

UPDATE membership_course SET region = '부산'
WHERE region IS NULL AND active = TRUE AND course_type = 'GOLF' AND name IN (
    '베이사이드로얄(25000)', '베이사이드로얄(30000)', '베이사이드프리미어(26000)', '부산', '아시아드', '아시아드(13000)',
    '아시아드(15000)', '아시아드(20000)', '아시아드(25000)', '해운대', '해운대(16000)', '해운대(9000)', '해운대VIP(30000)',
    '해운대VIP(48000)', '해운대VVIP(80000)', '해운대로얄(25000)'
);

UPDATE membership_course SET region = '경남'
WHERE region IS NULL AND active = TRUE AND course_type = 'GOLF' AND name IN (
    '동부산', '동부산(14000)', '동부산VIP(18000)', '동부산VIP(20000)', '동부산VVIP(30000)', '동부산주중(6000)',
    '동부산주중(8000)', '부곡', '부곡(3250)', '부곡(4000)', '부곡(4800)', '정산(35000)', '힐마루(17000)',
    '힐마루주중(3000)', '힐마루주중(5000)'
);

UPDATE membership_course SET region = '경북'
WHERE region IS NULL AND active = TRUE AND course_type = 'GOLF' AND name IN (
    '경주신라', '남안동일반(7000)', '남안동주중(2500)', '떼제베이스트(9,000)', '마우나오션', '마우나오션VIP(9500)',
    '마우나오션VVIP(55000)', '마우나오션주중(2500)', '선산', '인터불고경산', '해내다(25000)', '해내다(27000)'
);

UPDATE membership_course SET region = '강원'
WHERE region IS NULL AND active = TRUE AND course_type = 'GOLF' AND name IN (
    '오크밸리', '오크밸리(12000)', '오크밸리(15000)', '오크밸리주중가족', '오크밸리주중개인', '파인리즈', '파인리즈(30000)'
);

UPDATE membership_course SET region = '충북'
WHERE region IS NULL AND active = TRUE AND course_type = 'GOLF' AND name IN (
    '아난티중앙가족(舊에머슨)', '아난티중앙개인(舊.에머슨)', '아난티중앙개인(舊에머슨)', '천룡', '천룡(15000)'
);

UPDATE membership_course SET region = '울산'
WHERE region IS NULL AND active = TRUE AND course_type = 'GOLF' AND name IN (
    '보라(29000)', '보라(35000)', '보라(37000)', '보라(39000)'
);

UPDATE membership_course SET region = '제주'
WHERE region IS NULL AND active = TRUE AND course_type = 'GOLF' AND name IN (
    '크라운주중(500)', '핀크스', '핀크스(10000)'
);

UPDATE membership_course SET region = '세종'
WHERE region IS NULL AND active = TRUE AND course_type = 'GOLF' AND name IN (
    '세종에머슨', '세종에머슨주중(3000)'
);

UPDATE membership_course SET region = '인천'
WHERE region IS NULL AND active = TRUE AND course_type = 'GOLF' AND name IN (
    '인천국제'
);

UPDATE membership_course SET region = '전남'
WHERE region IS NULL AND active = TRUE AND course_type = 'GOLF' AND name IN (
    '골드레이크주중(3000)'
);

UPDATE membership_course SET region = '전북'
WHERE region IS NULL AND active = TRUE AND course_type = 'GOLF' AND name IN (
    '무주덕유산'
);
