이 문서는 정본인 영문 [README.md](README.md)의 한국어 번역이며 2026-12-28 기준입니다. 두 문서가 어긋나면 영문판이 맞습니다.

# Batch Control

CI 서버가 아니라 **배치 실행 관리 도구**로 운영되는 Jenkins 인스턴스를 위한 실행 승인, 기간
제한 변경 권한, 빌드와 따로 보관되는 감사 이력.

야간·주기 운영 작업을 Jenkins로 돌리고, 잡을 손으로 시작하거나 잡이 하는 일을 바꾸는 것이 운영
변경인 팀을 위한 플러그인입니다. 설치만으로 달라지는 것은 없습니다. 두 통제 모두 관리자가 켤
때까지 꺼져 있습니다.

**문서(영문):** [시작하기](docs/features/getting-started.md) ·
[개념](docs/features/concepts.md) · [전체 기능](docs/features/README.md) ·
[권한](docs/features/reference/permissions.md) · [알려진 제약](docs/LIMITATIONS.md)

## 동작 모습

**요청자 화면:** 보호된 잡을 손으로 빌드하면 거부되고 같은 값이 사유와 함께 실행 요청으로
올라가며, approver-1이 승인하면 그 값 그대로 빌드가 한 번 실행됩니다.

![요청자 화면을 녹화한 애니메이션. requester로 로그인한 상태이고, 위쪽 단계 표시줄에 Press Build, Refused, Send request, Approved, runs once가 차례로 켜집니다. 요청자가 batch » daily-settlement의 빌드 양식에 BUSINESS_DATE 2026-10-08, SCOPE ALL을 넣고 DRY_RUN은 체크하지 않은 채 Build를 누릅니다. 빌드는 시작되지 않고, 그 사실을 알리는 안내가 테두리로 강조된 Request Run 양식이 같은 값이 채워진 채 열립니다. 요청자는 사유를 적고 approver-1이 체크된 상태로 제출합니다. approver-1이 코멘트를 달아 승인하자 요청은 Executed 상태가 되어 실행 #3과 연결되고, 그 콘솔에는 승인된 요청 정보와 함께 business date 2026-10-08, scope ALL, dry run false로 정산하는 출력이 찍힙니다.](docs/images/flow-requester.gif)

**결재자 화면:** 대기 중인 실행 요청의 사유와 파라미터를 제출된 그대로 확인하고 코멘트를 달아
승인하면, 그 빌드가 Run Dashboard에 실행 원인 *Approved request*로 나타납니다.

![결재자 화면을 녹화한 애니메이션. approver-1로 로그인한 상태이고, 위쪽 단계 표시줄에 Request arrives, Check the values, Approve, Runs once, logged가 차례로 켜집니다. Run Requests에는 requester가 올린 batch/daily-settlement의 대기 중인 요청 한 건이 있습니다. 요청 화면에서는 사유 Vendor file came late와 파라미터 BUSINESS_DATE 2026-10-08, SCOPE ALL, DRY_RUN false가 각각 테두리로 강조되어 있고, 바로 아래에 Decision 영역이 이어집니다. 결재자가 코멘트 Vendor confirmed, go ahead를 입력하고 Approve를 누르면 상태가 Approved, waiting to run으로 바뀌고 결정한 사람으로 approver-1이 표시됩니다. 이어서 Dashboard에 batch/daily-settlement #3이 Success, 실행 원인 Approved request, 사용자 requester, 같은 파라미터 값 세 개와 함께 나타납니다.](docs/images/flow-approver.gif)

두 녹화 모두 Docker Compose 데모로 찍었습니다. [`demo/`](demo/README.md)의 데모로 직접 해 볼
수 있습니다.

## 주요 기능

- **[실행 승인](docs/features/run-approval.md).** 사람이 보호된 잡을 수동으로 실행하면(Build Now, REST, CLI, Replay) 큐 진입
  시점에 거부되고 실행 요청이 됩니다. 지정된 결재자만 결정할 수 있고, 처음 내려진 결정으로 요청이
  닫히며, 자기 요청은 승인할 수 없습니다(관리자는 설정에서 막지 않는 한 가능합니다.
  [결재자 지정](docs/features/approver-sets.md) 참고). 승인된 빌드는
  결재자가 본 파라미터를 그대로 받아 한 번만 실행됩니다.
- **[활성화](docs/features/job-activation.md).** 실행 통제가 켜진 동안 만든 잡은 **Require approval to run**,
  **Block cron (timer) triggers**, **Block upstream triggers**가 체크된 채로 시작합니다.
  결재자가 활성화할 때까지 타이머, 업스트림 트리거, SCM 트리거, 웹훅으로 실행되지 않으며,
  타이머와 업스트림 트리거는 해당 스위치까지 해제해야 실행됩니다. 보류(hold) 요청이 승인되면
  활성화된 잡이 다시 운영에서 빠집니다. 기존 잡은 일정대로 계속 실행됩니다.
- **[권한 창](docs/features/change-control.md).** 상시 권한이 없는 사용자가 잡 하나나 폴더 하나에 대해 `CREATE`, `CONFIGURE`,
  `DELETE`를 제한된 시간 동안 요청합니다. 창은 스스로 닫힙니다. 변경 통제가 켜진 동안에는 상시
  권한으로 잡을 삭제할 수 있는 사용자도 승인된 `DELETE` 창이 있어야 삭제할 수 있습니다(관리자는
  예외).
- **빌드와 무관한 [감사 이력](docs/features/audit-history.md).** 실행, 요청, 결정, 모든 경로(UI, REST, CLI, Job DSL)에서 일어난
  diff가 붙은 설정 변경, 실패가
  `$JENKINS_HOME/batch-control/` 아래에 보관되며, 이력 화면,
  [실행 대시보드](docs/features/dashboard.md), [변경 기록](docs/features/change-records.md),
  [CSV 내보내기](docs/features/csv-and-monthly-summaries.md)를 제공합니다.
  보관 기간이 끝나기 전에는 수정하거나 삭제할 방법이 없습니다.
- **[인시던트](docs/features/incidents.md).** 실패하거나 불안정한 실행은(기본값이며, 설정에서 중단된 실행을 추가할 수
  있습니다) 콘솔 마지막 100줄과 함께 인시던트(오류 건)를 엽니다. 확인, 해결, 요청을 통한
  재실행으로 처리합니다.
- **[채팅·웹훅 알림](docs/features/chat-and-webhook-notifications.md).** 결재자가 Slack, Microsoft Teams(Workflows), Google Chat, 또는 JSON 웹훅(HMAC-SHA256
  서명 선택)을 받는 시스템으로 요청 소식을 받습니다. 메시지는 요청 화면으로 연결될 뿐이고 결정은
  Jenkins에서 합니다. Jenkins 관리자가 채널을 추가할 때까지 꺼져 있습니다.
- **[기록 내보내기](docs/features/record-export.md).** 모든 기록을 Jenkins가 직접 쓰는 PostgreSQL, MySQL 또는 MariaDB 데이터베이스의 고정된 `bc_*` 테이블이나
  서명된 JSON 웹훅으로 빠짐없이 계속 복사해, 감사와 Jenkins보다 긴 보관에 씁니다. Jenkins 관리자가 대상을
  추가할 때까지 꺼져 있습니다.
- **기존 보안 설정과 맞물림.** Matrix Authorization Strategy와 Role-based Authorization
  Strategy의 Batch Control 변형을 통해 동작합니다([권한 전략](docs/features/authorization-strategies.md)).
  [이메일 알림](docs/features/mail-notifications.md)(기본값은 꺼짐)을 지원하고,
  [Configuration as Code](docs/features/configuration-as-code.md)로, Pipeline 잡은
  [`properties` 스텝](docs/features/pipeline-step.md)으로도 설정할 수 있습니다. 스크립트와
  대시보드용 [조회 엔드포인트](docs/features/rest-api.md)가 있습니다.

## 스크린샷

각 스크린샷에 그려 넣은 테두리는 봐야 할 곳을 표시합니다.

### 1. 설정(관리자)

**관리자:** 실행 통제와 변경 통제 중 하나 또는 둘 다를 켜고 결재자 목록을 적습니다.

![Manage Jenkins → System의 Batch Control 섹션으로, 설정이 Switches, Approval, Permission windows, Incidents and retention, Notifications and strategy의 다섯 묶음으로 나뉘어 있습니다. Switches 아래에서 테두리 하나는 둘 다 체크된 Enable run control과 Enable change control 체크박스를, Approval 아래에서 다른 하나는 approver-1, approver-2, admin이 적힌 Approvers 목록을 둘러싸고 있습니다. 그 아래로 Send e-mail notifications와 Add channel 버튼이 있는 Chat and webhook notifications까지 나머지 설정이 이어집니다.](docs/images/global-config.png)

### 2. 보호된 잡 실행(실행 통제)

**요청자:** 승인이 필요한 잡에서 **Request Run**(실행 요청)을 골라 사유를 적고 결재자를
지정합니다.

![잡 batch » daily-settlement의 Request Run 양식으로, 잡의 사이드바에서 Request Run이 선택되어 있습니다. 테두리는 내용이 입력된 Reason 입력란과 Approvers 체크박스를 둘러싸고 있고, approver-1은 체크되어 있으며 approver-2와 admin은 체크되어 있지 않습니다. 그 아래로 잡의 빌드 파라미터 세 개와 Submit Request 버튼이 이어집니다.](docs/images/request-run.png)

**결재자:** 사유와 파라미터를 읽고 **Approve**(승인) 또는 **Reject**(반려)를 고릅니다.

![결재자가 보는 대기 중인 실행 요청(화면 제목은 Run request: batch/daily-settlement). 상태 Pending, 요청자, 결재자, 요청 ID, 사유, 파라미터 값 세 개가 표시됩니다. Decision 아래에는 코멘트 입력란 하나가 있고, 나란히 놓인 Approve와 Reject 버튼을 테두리 하나가 함께 둘러싸고 있습니다. 그 아래에 잡의 최근 실행 두 건이 이어집니다.](docs/images/approval.png)

**`BatchControl/ViewHistory` 권한이 있는 사람:** **History**(이력)에서 그 요청을 찾아 누가
요청하고 누가 결정했는지, 그리고 실행되었다는 것을 확인합니다.

![실행 요청 8건을 잡, 요청자, 결재자, 결정한 사람, 상태, 생성 시각, 결정 시각과 함께 나열하는 Batch Control History 화면의 Requests 보기. 테두리는 첫 번째 행(batch/daily-settlement, 요청자 requester, 결정한 사람 approver-1, Executed)을 둘러싸고 있습니다. 나머지 7건 중 4건은 Executed, 1건은 Pending, 1건은 Cancelled, 1건은 Rejected입니다.](docs/images/history.png)

### 3. 안전한 잡 변경(변경 통제)

**요청자:** 권한 창(여기서는 잡 하나에 대한 60분간의 `CONFIGURE`)을 요청하고 사유를 적습니다.

![잡 batch/nightly-load가 미리 채워진 Request Change Permission 양식. 테두리 하나는 Configure가 체크되고 Create와 Delete는 체크되지 않은 Actions와 60 minutes로 설정된 Duration을, 다른 하나는 내용이 입력된 Reason 입력란을 둘러싸고 있습니다. 그 아래에 결재자 두 명이 체크되어 있고, 맨 아래에 Request Grant 버튼이 있습니다.](docs/images/permission-window.png)

**결재자:** 요청 내용을 읽고 **Approve** 또는 **Reject**를 고릅니다. 승인된 창은 시간이 다 되면
스스로 닫힙니다.

![결재자가 보는 대기 중인 권한 창 요청(화면 제목은 Grant request: batch/nightly-load). Freestyle project batch/nightly-load, 동작 CONFIGURE, 60 minutes, 상태 Pending, 요청자, 결재자, 사유가 표시되고, 이 창으로는 이름을 바꿀 수 없다는 안내와 빌드가 실행되는 계정에 대한 경고가 있습니다. Decision 아래에서 테두리 하나는 Approve 버튼을, 다른 하나는 Reject 버튼을 둘러싸고 있습니다.](docs/images/permission-window-approval.png)

## 요구 사항

- **Jenkins 2.568.3 이상**, **Java 21 또는 25**.
- **필수 플러그인:** `cloudbees-folder`, `ionicons-api`, `caffeine-api`, `credentials`,
  `plain-credentials`. 설치할 때 자동으로 해결됩니다.
- **권한 매트릭스를 그려 주는 권한 전략**, 예를 들어 Matrix Authorization Strategy나 Role-based
  Authorization Strategy. "Logged-in users can do anything"에서는 Batch Control 권한을 할당할 수
  없습니다.

Batch Control은 아래 플러그인 없이도 로드되지만, 설치되어 있다면 최소 이 버전이어야 합니다.

| 선택 플러그인 | 최소 버전 |
|---|---|
| `matrix-auth` | 3.3 |
| `role-strategy` | 927.v9cf5527c4085 |
| `configuration-as-code` | 2121.v86fe99d4b_b_a_b_ |
| `mailer` | 534.v1b_36f5864073 |
| `rebuild` | 338.va_0a_b_50e29397 |
| `file-parameters` | 433.va_0b_80359d54d |
| `postgresql-api` | 42.7.11-94.v50c5c1c8f3b_d |
| `mariadb-api` | 로드: 3.5.10-202.v20418813713a_, 사용: 4.0.0 이상 |

더 오래된 버전이 설치되어 있으면 Batch Control이 로드되지 않습니다. **Plugins → Available
plugins**는 업그레이드를 함께 제안하지만 **Deploy Plugin**은 제안하지 않으므로, 먼저
업그레이드하십시오. `mariadb-api`는 MySQL / MariaDB 기록 내보내기 대상에만 필요하며, 이 대상은
4.0.0 이상(예: `4.0.0-212.v0c55d89d2c44`)에서만 연결합니다. 더 오래된 버전이면 Batch Control은
로드되지만 대상이 "the MariaDB API plugin 4.0.0 or later is required"라고 표시합니다.

## 설치

**Manage Jenkins → Plugins → Available plugins**에서 *Batch Control*을 검색해 설치하거나, 직접
빌드한 것을 **Advanced settings → Deploy Plugin**에서 올립니다. 빌드에는 Maven과 JDK 21 또는
25가 필요하며, `mvn clean package`가 `target/batch-control.hpi`를 만듭니다.

## 로컬에서 체험하기

`demo/`의 Docker Compose 데모는 Batch Control이 설치되고 두 통제가 켜진 일회용 Jenkins를
띄웁니다. 사용자 세 명과 보호된 잡 두 개가 준비되어 있습니다. 저장소 루트에서
`cd demo && docker compose up`을 실행하고(처음 시작할 때는 이미지를 빌드하느라 몇 분 걸립니다)
<http://localhost:8080/> 주소로 접속합니다. 로컬 평가 전용입니다. Jenkins는 127.0.0.1에서만 접속을 받고
비밀번호는 고정되어 있습니다. 로그인 정보와 따라 해 보기는 [`demo/README.md`](demo/README.md)에
있습니다(영문).

## 빠른 시작

1. **Manage Jenkins → System → Batch Control**에서 **Enable run control**을 체크하고(권한 창이
   필요하면 **Enable change control**도), **Approvers**에 결재자의 사용자 ID를 적은 뒤
   저장합니다. `Overall/Administer` 없이 `BatchControl/Manage`만 가진 사람은 같은 항목이 있는
   **Batch Control → Configuration**을 씁니다.
2. 변경 통제를 쓸 때만 Batch Control 전략을 선택합니다. **Manage Jenkins**의 모니터가
   **Install the Batch Control variant**를 제안합니다
   ([자세한 내용](docs/USER-GUIDE.md#2-select-a-batch-control-authorization-strategy)).
3. 요청자에게는 `BatchControl/Request`, 결재자에게는 `BatchControl/Approve`를 주고, 둘 다
   `Overall/Read`와 `Item/Read`도 줍니다.
4. 잡의 **Batch Control** 섹션에서 **Require approval to run**을 체크합니다.
5. 요청자가 잡에서 **Request Run**을 골라 파라미터, 사유, 결재자를 입력하고 제출합니다.
6. 결재자가 **Batch Control**(**☰** 메뉴) → **Run Requests**를 열고 **Approve**(승인) 또는
   **Reject**(반려)를 고릅니다. 승인되면 빌드가 큐에 들어갑니다.

실행 통제가 켜진 동안 만든 잡은 무인 실행 전에 활성화 승인이 필요합니다
([잡 활성화](docs/features/job-activation.md)). [시작하기](docs/features/getting-started.md)가 같은
단계를 스크린샷과 함께 설명하고, [전역 설정](docs/features/global-settings.md)이 모든 항목을
설명합니다(문서는 영문으로만 제공됩니다).

## 켜기 전에 읽어 둘 것

- [관리자는 막히지 않고 기록됩니다](docs/USER-GUIDE.md#administrators-are-recorded-not-stopped):
  `Overall/Administer`는 모든 Batch Control 권한을 함의합니다.
- [업스트림 잡은 진입점입니다](docs/USER-GUIDE.md#upstream-jobs-are-entry-points): 보호된 잡을
  트리거하도록 허용된 잡은, 그 잡을 시작할 수 있는 누구를 위해서든 보호된 잡을 실행합니다.
- [새 잡 잠금과 활성화를 미리 계획하십시오](docs/USER-GUIDE.md#plan-for-the-new-job-lock-and-activation-before-enabling-run-control).
  스크립트나 Job DSL로 잡을 만든다면 특히 그렇습니다.
- [Pipeline `properties` 스텝은 설정 화면 저장과 같습니다](docs/USER-GUIDE.md#4-configure-jobs):
  권한 창 없이 잡의 Batch Control 설정을 바꿉니다.
- [변경 통제를 끄면 진행 중인 작업이 끊깁니다](docs/USER-GUIDE.md#turning-change-control-off-cuts-off-work-in-progress):
  열린 창이 모두 즉시 회수됩니다.

## 권한

| 권한 | 허용하는 것 |
|---|---|
| `BatchControl/Request` | 실행, 활성화, 보류 요청 생성(그 잡의 `Item/Read` 필요, `Item/Build`는 필요 없음) |
| `BatchControl/Approve` | 실행, 활성화, 보류, 권한 창 요청의 승인 또는 반려 |
| `BatchControl/RequestGrant` | 임시 변경 권한 요청 |
| `BatchControl/ViewHistory` | 모든 잡에 대한 이력 화면, 대시보드, CSV 내보내기 조회와 인시던트 확인·해결 |
| `BatchControl/Manage` | 전역 설정 관리와 권한 창 회수(`Overall/Administer`가 함의) |

[전체 규칙](docs/features/reference/permissions.md)(Batch Control이 확인하는 Jenkins 기본 권한 포함).

## 문서

기능마다 [`docs/features/`](docs/features/README.md) 아래에 별도 문서가 있습니다(영문).
[시작하기](docs/features/getting-started.md)와 [개념](docs/features/concepts.md)부터 읽고, 역할에 맞는
문서로 넘어가십시오.

| 역할 | 읽을 문서 |
|---|---|
| 설정하는 관리자 | [Getting started](docs/features/getting-started.md), [Global settings](docs/features/global-settings.md), [Authorization strategies](docs/features/authorization-strategies.md), [Configuration as Code](docs/features/configuration-as-code.md) |
| 잡을 실행하거나 바꾸는 요청자 | [Run approval](docs/features/run-approval.md), [Change control and permission windows](docs/features/change-control.md) |
| 결재자 | [Run approval](docs/features/run-approval.md), [Approver sets](docs/features/approver-sets.md), [Job activation](docs/features/job-activation.md) |
| 감사 담당자 | [Audit history](docs/features/audit-history.md), [Change records](docs/features/change-records.md), [CSV exports and monthly summaries](docs/features/csv-and-monthly-summaries.md), [Record export](docs/features/record-export.md) |
| 장애를 처리하는 운영자 | [Incidents](docs/features/incidents.md), [Run dashboard](docs/features/dashboard.md) |

참조: [권한](docs/features/reference/permissions.md),
[Configuration as Code 키](docs/features/reference/casc.md),
[웹훅 페이로드](docs/features/reference/webhook-payloads.md),
[REST API](docs/features/rest-api.md).

- [알려진 제약](docs/LIMITATIONS.md): 전체 목록. 어느 통제든 켜기 전에 읽어 둘 만합니다.
- [사용자 가이드](docs/USER-GUIDE.md): 예전의 한 페이지짜리 가이드. 기존 링크를 위해
  남겨 두었습니다.
- 이슈와 기능 요청: <https://github.com/jenkinsci/batch-control-plugin/issues>.

## 기여

이슈와 풀 리퀘스트를 환영하며, 안내서는 [`CONTRIBUTING.md`](CONTRIBUTING.md)입니다.
`docs/SPEC.md`는 기능 계약이고(코드와 스펙이 어긋나면 코드가 틀린 것입니다), 이 문서와
`docs/DECISIONS.md`, `docs/ARCHITECTURE.md`는 대부분 한국어로 쓰였으며 새로 추가된 절은
영어입니다.

## 보안 취약점 신고

GitHub 이슈는 **열지 마십시오.** Jenkins의
[**SECURITY** 프로젝트](https://issues.jenkins.io/secure/CreateIssueDetails!init.jspa?pid=10180&issuetype=10103)에
`specific-plugin` 컴포넌트로 비공개 신고하고 요약에 플러그인 이름을 적거나,
`jenkinsci-cert@googlegroups.com`으로 메일을 보내십시오. 전체 정책:
<https://www.jenkins.io/security/reporting/>.

## 라이선스

MIT. [`LICENSE`](LICENSE) 참고.
