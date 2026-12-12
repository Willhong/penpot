# 운영 배포 (PEN-21)

design.hktlabs.com(nucbox k3s, namespace `penpot`, Helm release `penpot`)에 서버 MCP를 배포하고, 기존 연결과 같이 쓰는지와 롤백을 확인한 기록이다. 빌드·배포 파일은 [`docker/hkt-deploy/`](../../../docker/hkt-deploy/)에 있다.

## 1. 사용 안내

1. 웹(https://design.hktlabs.com)에 로그인해 **Integrations** 메뉴에서 MCP 키를 한 번 만든다. 웹 없이 키를 발급하는 기능은 없다(사용자 결정, 2026-10-15).
2. MCP 클라이언트에 다음 주소를 등록한다. 이후 편집·조회·내보내기는 웹을 열지 않고 MCP만으로 한다.

   ```
   https://design.hktlabs.com/mcp/stream?userToken=<MCP 키>&executor=server
   ```

   - `&executor=server`를 빼면 지금까지처럼 브라우저 플러그인으로 실행한다. 그때는 Penpot 탭에서 메인 메뉴 → MCP → Connect가 필요하다.
   - 서버 실행은 `execute_code`의 `fileId`로 열 파일을 정한다. 처음 쓸 때는 `penpotMgmt.listProjects()`로 프로젝트를 받고, 그 프로젝트의 `listFiles()` / `createFile({ name })`으로 파일을 찾거나 만든다.
3. 실패는 오류 코드로 온다(`03-runtime-contract.md` §7). 사용자가 흔히 보는 것:

   | 코드 | 뜻 | 할 일 |
   |---|---|---|
   | `forbidden` | MCP 키가 없거나 지워졌거나 만료됨 | 웹에서 키를 다시 만들고 클라이언트 설정을 바꾼다 |
   | `not-found` | 파일이 없거나 이 사용자가 읽을 수 없음, 읽기 전용 파일에 쓰기 | 파일 id와 공유 권한을 확인한다 |
   | `precondition-failed` | `ifUnchangedSinceRevn` 뒤에 다른 사람이 파일을 바꿈 | 파일을 다시 읽고 새 `requestId`로 시도한다 |
   | `resource-limit` | 시간·변경 수·계산 대기 상한을 넘음 | 작업을 나누거나 `async: true`로 실행한다 |

## 2. 배포 구성

| 구성 | 값 |
|---|---|
| 이미지 | `harbor.hktlabs.com/library/penpot-{frontend,backend,exporter,mcp-executor}:hkt-<sha>`. admin console은 upstream 이미지(소스가 이 저장소에 없다)를 Harbor에 옮겨 쓴다: `penpot-admin-console:2.20.0`. k3s는 Docker Hub에서 받지 못한다(401) |
| MCP 이미지 | release MCP 이미지 위에 frontend `:executor` 빌드, 그 빌드가 import하는 frontend `node_modules`, render-wasm, `index.html`(보고하는 버전)을 얹는다 (`Dockerfile.mcp-executor`) |
| 실행 방식 | `PENPOT_MCP_EXECUTOR=optional`: 브라우저 플러그인이 기본, 주소에 `executor=server`가 있으면 서버 실행 |
| 인증 | backend `enable-access-tokens` 필수. 없으면 backend가 `Authorization` 헤더를 읽지 않아 모든 서버 실행이 `forbidden`이다. MCP pod에 `PENPOT_SECRET_KEY`를 줘 backend와 같은 `mcp` 공유 키를 만든다 |
| 실행기 상한 | 동시 실행 8, 세션 8, pod 메모리 상한 8 GiB (기본값은 호스트 32 CPU·124 GB 기준이라 크다) |
| backend 주소 | 실행기는 `http://penpot:8080`(frontend nginx)로 backend를 부른다 |

## 3. 빌드와 배포

nucbox에서 빌드한다(맥은 arm64). 약 15분.

```sh
# 커밋이 origin에 없으면 맥에서 bundle로 옮긴다
git bundle create /tmp/hkt.bundle develop ^<nucbox에 있는 커밋>
scp /tmp/hkt.bundle will@100.77.154.10:build/
ssh will@100.77.154.10 'cd ~/build/penpot-deploy && git fetch ~/build/hkt.bundle develop:refs/heads/hkt-local'

# nucbox: 빌드와 Harbor push
docker/hkt-deploy/build.sh <commit> --push

# 맥: 배포 전 백업, 배포
kubectl -n penpot exec postgres-0 -- sh -c 'pg_dump -U "$POSTGRES_USER" -d penpot -Fc' > <백업>/penpot.pgdump
kubectl -n penpot exec deploy/penpot-backend -- tar -C /opt/data -czf - assets > <백업>/assets.tgz
helm -n penpot get values penpot -o yaml > <백업>/helm-values.yaml   # 처음 배포 때 한 번
T=hkt-<sha>
helm -n penpot upgrade penpot penpot/penpot --version 1.11.3 \
  -f <백업>/helm-values.yaml -f docker/hkt-deploy/values.yaml \
  --set-string frontend.image.tag=$T,backend.image.tag=$T,exporter.image.tag=$T,mcp.image.tag=$T \
  --wait --timeout 8m
```

## 4. 롤백

2.18.3 → 2.19 업그레이드는 DB 마이그레이션 0153~0156을 적용한다(`http_session` 테이블과 옛 썸네일 테이블 삭제 포함). 이미지만 되돌리면 2.18.3 backend가 바뀐 스키마로 돈다. 그래서 롤백은 DB 복원과 함께 한다.

```sh
kubectl -n penpot scale deploy penpot-backend penpot-exporter penpot-mcp penpot-frontend --replicas=0
kubectl -n penpot exec postgres-0 -- sh -c 'dropdb -U "$POSTGRES_USER" --force penpot && createdb -U "$POSTGRES_USER" penpot'
kubectl -n penpot exec -i postgres-0 -- sh -c 'pg_restore -U "$POSTGRES_USER" -d penpot --no-owner' < <백업>/penpot.pgdump
helm -n penpot rollback penpot <업그레이드 전 revision> --wait
# assets: /opt/data/assets 는 마운트 지점이라 맨 위 디렉터리를 건너뛰고 푼다
kubectl -n penpot exec -i deploy/penpot-backend -- tar -C /opt/data/assets --strip-components=1 --no-same-permissions -m -xzf - < <백업>/assets.tgz
```

업그레이드 뒤에 생긴 데이터는 롤백하면 사라진다.

리허설: `BACKUP_DIR=<백업> TAG=hkt-<sha> docker/hkt-deploy/rollback-rehearsal.sh`가 별도 namespace(`penpot-rollback-test`)에서 2.18.3 설치 → 업그레이드 → 위 절차로 롤백까지 돌린다. 운영 namespace는 건드리지 않는다.

## 5. 확인 결과 (2026-10-16, `41b20fcbe`, Helm revision 4)

| 완료 기준 | 결과 |
|---|---|
| 검증본과 같은 버전 | `41b20fcbe` = PEN-9 최종 확인 뒤 커밋 + 아래 결손 수정 1건. 네 이미지 모두 같은 커밋에서 빌드, 실행기가 보고하는 버전 `2.19.0-RC1-291-g41b20fcbe` |
| 브라우저 없이 편집·출력 | 서버 실행으로 파일 만들기 → flex 보드·한글 텍스트·사각형 저장 → 레이아웃 값 다시 읽기(텍스트 24,24 / 사각형 24,68) → PNG 내보내기(320×200, 한글 정상) |
| 열린 브라우저 실시간 반영 | 파일을 연 탭에 서버 변경(색·크기)이 새로고침 없이 나타남 |
| 기존 클라이언트 공존 | 같은 MCP 서버에서 브라우저 플러그인 경로(탭 Connect, `executor` 없음)로 읽기·쓰기 → 서버 실행으로 같은 값 읽힘. Hermes·Claude Code·BB의 등록 주소를 `executor=server`로 바꾼 뒤 BB·Claude Code에서 실제 호출 성공 |
| 인증 회수 | 새 프로필의 MCP 키로 실행 성공 → 키를 지운 뒤 같은 세션·새 세션 모두 `forbidden`, 저장 없음 (`experiments/pen21_auth_check.py`) |
| 권한 거부 | 그 키로 다른 사용자의 파일을 열면 `not-found`, 저장 없음. 같은 세션의 자기 파일 작업은 계속 됨 |
| 재시작 | MCP pod 재시작 뒤 첫 실행이 저장(revn 3→4). backend 재시작 뒤 같은 값 읽힘 |
| 롤백 | 리허설 통과: 2.18.3 (마이그레이션 163개) → 업그레이드 (170개, `http_session` 삭제) → 롤백 뒤 2.18.3 이미지 5개, 마이그레이션 163개, `http_session` 복구, 새 마이그레이션 적용 없음, backend 오류 0, assets 53/53, frontend·`/readyz` 정상 |

### 배포 중 고친 결손

- **키를 지운 뒤 오류 코드**: 세션이 살아 있는 동안 키를 지우면 다음 호출이 `forbidden`이 아니라 `execution-error: http error`였다. backend의 401이 Plugin API를 거쳐 사용자 코드의 예외로 올라왔고, 저장·파일 열기만 계약 코드로 바꾸고 있었다. 실행기 bundle의 `errorCode`가 그런 예외를 `forbidden`으로 알려 준다(`41b20fcbe`). 저장은 고치기 전에도 일어나지 않았다.
- **배포 조건**: `enable-access-tokens`가 없으면 서버 실행이 전부 거부된다(위 2절). 검증 스택에는 켜져 있어 PEN-9에서 드러나지 않았다.
- **실행기 이미지의 버전**: 실행기는 wasm 디렉터리 위의 `index.html`에서 버전을 읽는다. 이미지에 넣지 않으면 `penpot.version`이 빈 값이다.

### 남은 것

- backend 로그에 `audit-log-archive` cron 오류가 매번 남는다(`:app.db/pool` 누락). upstream develop 코드이고 편집 동작과 무관하다.
- 운영 데이터로 롤백을 실제 실행하지는 않았다. 같은 백업으로 별도 namespace에서 리허설했다.
- `build.sh`의 마지막 두 수정(스모크 단계가 끝나지 않던 문제, `index.html` 복사)은 이번 빌드에서 같은 단계를 손으로 돌려 반영했다. 고친 스크립트를 처음부터 끝까지 다시 돌리지는 않았다.

## 6. upstream 동기화 배포 (2026-12-12, `c39b2b8b9`, Helm revision 9)

upstream develop(`31c139b49`, 2026-12-11)을 합친 `0df8d8fe1`과 배포에서 드러난 결손 수정을 올렸다. 배포 전 백업은 `~/backups/penpot/2026-12-12-pre-upstream-sync/`(pg_dump, assets, helm values)에 있다. backend가 마이그레이션 11개(0155-add-idx-to-file-change ~ 0162, 합계 170 → 181개)를 적용했으므로 되돌릴 때는 4절대로 이 백업을 복원하고 revision 4로 돌린다.

| 완료 기준 | 결과 |
|---|---|
| 검증 | Docker 개발 환경에서 render-wasm·common·backend·frontend·exporter·mcp·plugins의 lint·test·fmt 통과 |
| 웹 | `/`, `/readyz` 200, 화면이 보고하는 버전이 배포 커밋 |
| admin console | `/admin-console/`이 로그인 화면으로 보낸다(redirect 반복 없음) |
| 서버 실행 편집 | 새 파일에 flex 보드·한글 텍스트·사각형 저장(revn 0→1), 다시 읽은 위치 텍스트 24,24 / 사각형 24,63. 새 세션에서 색·크기 변경 저장(revn 2) |
| 서버 실행 출력 | PNG 320×200, 한글 정상 |
| 열린 브라우저 실시간 반영 | 파일을 연 탭에 서버 변경(색·크기)이 새로고침 없이 나타남. AI presence 표시도 보임 |
| 인증 회수·권한 거부 | `pen21_auth_check.py`: 남의 파일 `not-found`, 키를 지운 뒤 같은 세션·새 세션 모두 `forbidden`, 저장 없음 |

### 배포 중 고친 결손

- **admin console redirect 반복**: upstream frontend nginx가 `/admin-console`을 떼고 넘긴다(#12358). 2.18.3 console은 그 접두사를 다시 붙여 redirect해서 끝없이 돈다. 같은 nginx와 나온 2.20.0 console로 올렸다.
- **실행기 메모리 초과**: upstream은 schema를 처음 검사할 때 만들도록 바꿨는데(#12711), release 빌드마다 켜는 설정이라 이 fork의 `:executor` 빌드에는 꺼져 있었다. 실행기가 시작하자마자 512 MB 한도를 넘겨 모든 서버 실행이 `engine-error`였다. 켠 뒤 시작 직후 heap 886 MB → 186 MB.
- **서버 출력 실패**: upstream이 plugin 출력에 GPU 크기 확인(`export_target`)을 넣었다. 실행기는 GPU 없이 돌아 `WASM Error (wasm-critical)`로 멈췄다. 실행기에서는 이전처럼 CPU raster로 바로 간다.
- **키 회수 오류 코드**: upstream `penpotMgmt`가 backend 오류를 ex-data 없는 오류로 바꿔 넘겨, 키를 지운 뒤의 호출이 `forbidden`이 아니라 `execution-error`로 왔다. 두 모양을 모두 `forbidden`으로 알린다.
- **빌드 스크립트**: release 빌드가 JS를 `js/<버전>/`에 두도록 바뀌어 번역·render-wasm 복사 경로를 고쳤고, upstream이 지운 `frontend/text-editor`를 복사 목록에서 뺐다.

### 남은 것 (2026-12-12)

- **공유 팀의 역할 변경**: backend가 팀 멤버 역할 변경·소유자 이전 때 admin console의 `api/teams/<id>/viewers`를 묻는데, 2.20.0 console에는 없어 406이 오고 그 동작이 실패한다. 공유 팀이 0개라 지금 막힌 사용자는 없고, 화면 표시용 조회는 backend 로그에 `nitrate request failed` 오류만 남긴다. 사용자 결정(2026-12-12): 그대로 두고, 이 API가 있는 upstream admin console이 나오면 Harbor에 옮겨 `values.yaml`의 `adminConsole.image.tag`를 올린다.

## 7. 서버 실행기 권한 (2026-12-12, `f002956fd`, Helm revision 10)

서버 실행기는 MCP plugin의 `manifest.json`에 있는 권한 7개만 가졌다. 브라우저에서는 frontend가 plugin을 자기 목록(`register.cljs`의 `mcp-permissions`)으로 설치해 `allow:global`·`allow:localstorage`·`manage:projects`·`manage:teams`·`manage:delete`까지 받는다. 그래서 `penpotMgmt.listTeams()`·`createTeam()`이 서버에서만 `Permission manage:teams is not granted`로 거부됐다. 실행기 manifest(`McpPluginManifest.ts`)를 frontend 목록과 같게 하고, 두 목록이 어긋나면 실패하는 시험을 넣었다.

| 확인 | 결과 |
|---|---|
| 배포 전 백업 | `~/backups/penpot/2026-12-12-mcp-permissions/penpot.pgdump` (목록 읽기 정상). migration 없음 |
| 팀 조회 | `listTeams()`가 팀 `Default`와 프로젝트 3개를 돌려준다 |
| 휴지통 이동 | 임시 파일을 만들고 `remove()`하면 `listDeletedFiles()`에 있고 Drafts 목록에서 빠진다 |
| 편집 | 기존 시험 파일 수정 저장(revn 4) |
