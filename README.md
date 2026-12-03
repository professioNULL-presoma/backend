# 원룸 계약서 분석 백엔드

프리소마 팀 프로젝트의 Spring Boot 백엔드.

## 첫 실행 및 빌드

Java 21과 저장소에 포함된 Gradle Wrapper를 사용한다. 첫 배포 확인용으로는 DB 없이 실행할 수 있다.

```sh
./gradlew bootRun
curl -i http://localhost:8080/health
```

응답은 HTTP 200과 `{"status":"ok"}` 본문이다.

빌드는 `./gradlew build`로 확인한다. 실행 가능한 Jar는 `build/libs/`에 생성된다.

## 첫 수동 배포

Docker가 설치된 서버에서 저장소 루트를 열고 실행한다.

```sh
docker build -t presoma-backend .
docker run -d --name presoma-backend -p 8080:8080 presoma-backend
curl -i http://localhost:8080/health
```

외부에서 배포를 확인할 때는 브라우저에서 `http://<서버 IP>:8080/health`를 연다. `/health`는 서버 프로세스의 응답을 확인하는 경로다.

## 로컬 PostgreSQL 개발

Docker Compose가 필요하다. 저장소 루트에서 예시 파일을 복사하고 `.env`의 `DB_PASSWORD`에 로컬 전용 비밀번호를 입력한다. `.env`는 Git에서 제외된다.

```sh
cp .env.example .env
docker compose up -d --wait
./gradlew bootRun --args='--spring.profiles.active=postgres'
```

로컬 DB는 기본 `127.0.0.1:15432`에서 접근할 수 있다. 포트가 겹치면 `.env`의 `DB_PORT`를 바꾼다. DB를 중지하려면 `docker compose down`을 실행한다. 데이터는 Docker 볼륨에 유지된다.

`postgres` 프로필은 `.env` 또는 환경변수에서 DB 접속 정보를 읽는다. `.env`는 저장소 루트에 두고 예시와 같이 따옴표 없이 `KEY=value`로 작성한다. Flyway가 첫 스키마를 적용하며 이후 변경은 새 마이그레이션으로 관리한다.

## 회원가입·로그인

`postgres` 프로필에서 인증 API를 사용할 수 있다. 로그인용 `AUTH_JWT_SECRET`에는 `openssl rand -hex 32` 등으로 생성한 비밀값을 넣는다. 데이터베이스에는 현재 시행 중인 가입 개인정보 동의 문서(`SIGNUP_PRIVACY`)가 있어야 한다.

| API | 데이터 |
|---|---|
| `GET /api/v1/consent-documents?scope=signup` | 가입 개인정보 수집·이용 문서. 인증 없이 조회 |
| `GET /api/v1/consent-documents?scope=contract` | Bearer 토큰 필요. 계약서 처리·전문가 공유·연구 활용 문서 |
| `POST /api/v1/users` | `email`, `password`, `nickname`, `consentDocumentIds`를 받고 201과 `data.id` 반환 |
| `POST /api/v1/sessions` | `email`, `password`를 받고 201과 `data.accessToken`, `data.user` 반환 |
| `GET /api/auth/me` | Bearer 토큰으로 현재 회원의 `id`, `nickname` 확인 |

약관 조회의 `data.items`에는 시행 중인 문서가 유형별 최신 버전 한 건씩 담긴다. 시행 중인 문서가 없으면 빈 배열이다. 가입에는 `SIGNUP_PRIVACY` 문서 ID를 보낸다. 계약서 처리에 필요한 유형은 `CONTRACT_PROCESSING`이며, `EXPERT_SHARING`과 `RESEARCH_USE`는 선택 동의다. 기존 유형별 단건 조회에서도 계약용 문서를 읽을 때는 Bearer 토큰이 필요하다.

닉네임은 공백 제거 후 2~20자, 비밀번호는 영문과 숫자를 포함한 8자 이상이며 UTF-8 기준 최대 72바이트다. 로그인 토큰은 1시간 동안 유효하다.

### Postman에서 실패 응답 확인

`POST /api/v1/sessions`에 Body → raw → JSON으로 아래 예시를 보낸다. 가입되지 않은 테스트 이메일을 사용한다.

```json
{"email":"missing@example.invalid","password":"incorrect-demo-password"}
```

HTTP 401 응답 예시

```json
{"success":false,"data":null,"error":{"code":"INVALID_CREDENTIALS","message":"이메일 또는 비밀번호가 맞지 않아요.","details":[]}}
```

같은 경로에 깨진 JSON을 보내면 400 `INVALID_REQUEST`, 계약용 문서를 토큰 없이 조회하면 401 `AUTHENTICATION_REQUIRED`, 가입된 이메일로 다시 가입하면 409 `EMAIL_ALREADY_EXISTS`를 받는다. 프론트는 실패 사유를 `error.code`에서 읽는다.

## 업로드가 포함된 배포

백엔드 PR #8의 `V2__add_analysis_read_schema.sql`을 이번 `V3__record_upload_storage_location.sql`보다 먼저 적용한다. 첫 배포에는 두 파일을 담은 이미지를 사용하고, 배포 전후 `flyway_schema_history`에서 적용 순서를 확인한다. 이미 V2 없이 V3가 기록된 환경은 별도 복구 대상으로 다룬다. 백업에서 복원하거나 격리 복제본에서 V2의 순서 밖 적용을 재현한 뒤 해당 환경의 복구 배포에만 `--spring.flyway.out-of-order=true`를 검토한다.

### 만료된 업로드 원본 정리

정리는 기본적으로 꺼져 있다. 배포에서 사용할 때는 `UPLOAD_CLEANUP_ENABLED=true`를 설정한다. 기본 실행 간격은 10분이고, S3 파일 수정 시각부터 15분의 유예 시간을 둔다. 정리 대상은 지정한 S3 접두사에서 발견한 파일 중 로컬 DB에 발급 기록이 있고, 권한이 만료됐으며, 계약에 쓰이지 않은 객체다.

런타임 역할에는 업로드 접두사로 제한한 `s3:ListBucket`과 객체 단위 `s3:DeleteObject` 권한이 필요하다. 버전 관리 버킷에서 활성화하려면 대상 버전 삭제 권한도 준비한다. 등록된 원본이 같은 접두사에 있으므로 접두사 전체에 일괄 만료 규칙을 적용하면 안 된다.

런타임 역할의 접두사 제한 목록 권한은 파일 누락 확인에도 사용한다. 누락을 확인하면 등록 API는 409 `UPLOAD_NOT_READY`를 반환하고, 목록 조회까지 거절되면 접근 오류와 누락을 구분할 수 없어 503을 반환한다.

## 단건 분석 상태와 재촬영

두 API 모두 `Authorization: Bearer <accessToken>`이 필요하다. 다른 회원의 계약서나 삭제된 계약서는 404 `CONTRACT_NOT_FOUND`로 응답한다.

- `GET /api/v1/contracts/{contractId}`는 200과 `data`에 `contractId`, `analysisAttemptId`, `analysisStatus`, `hasResult`, `createdAt`, `updatedAt`, `analyzedAt`, `failure`, `retakePages`를 반환한다. 분석 시도가 없으면 `analysisAttemptId`는 `null`이다. `analyzedAt`은 이전 공개 성공본이 있으면 그 완료 시각이다. `failure`는 `FAILED`일 때만 공개용 `{code,message}`를 담는다. `retakePages`는 `RETAKE_REQUIRED`일 때 최신 시도의 재촬영 페이지 번호를 담고 그 외에는 빈 배열이다.
- `POST /api/v1/contracts/{contractId}/analyses`는 `RETAKE_REQUIRED` 또는 `FAILED`인 계약서에 새 파일 세트를 등록한다. 먼저 각 파일의 `POST /api/v1/uploads` 권한을 발급받고 S3에 PUT한다. 파일 세트는 계약서 전체이며, 사진 여러 장이면 페이지 순서대로 보낸다.

```json
{
  "previousAttemptId": "<단건 조회에서 받은 analysisAttemptId>",
  "files": [
    {
      "uploadId": "<권한 발급 응답의 uploadId>",
      "objectUrl": "<권한 발급 응답의 objectUrl>",
      "uploadOrder": 1
    }
  ],
  "consentDocumentIds": ["<시행 중인 계약서 처리 동의 문서 ID>"]
}
```

재분석 접수는 202와 기존 `contractId`, 새 `analysisAttemptId`, `analysisStatus: "UPLOADED"`, `hasResult`를 반환한다. 동일 요청을 재전송하면 202와 이미 생성된 시도 ID를 반환한다. 새 요청을 보냈는데 처리 중이면 409 `ANALYSIS_IN_PROGRESS`, 재촬영할 수 없는 상태면 409 `RETAKE_NOT_ALLOWED`, 요청의 시도 ID가 최신 시도와 다르면 409 `ANALYSIS_ATTEMPT_CHANGED`다. 이전 공개 결과가 있으면 유지한다.
