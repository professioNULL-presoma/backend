-- 이전 접수는 입력 해시만 있으므로 주소를 추정하지 않는다.
ALTER TABLE registry_checks ADD COLUMN address VARCHAR(500);
