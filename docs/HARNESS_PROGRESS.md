# 하네스 분리 작업: 어디까지 했나

마지막 갱신: 2026-12-29 저녁. 브랜치 `feat/kotlin-harness`. 안전 울타리까지는 커밋했고, 그 뒤의 7단계 작업은 아직 커밋하지 않았습니다.

이어서 할 때 읽는 순서: [`AGENTS.md`](../AGENTS.md) → [규약](HARNESS_MODEL_CONTRACT.md) → 이 파일 → [`harness_plan/migration.txt`](harness_plan/migration.txt)의 해당 STEP.

## 다음 세션을 시작할 때 붙여 넣을 말

```
하네스 분리 작업을 이어서 해줘. docs/HARNESS_PROGRESS.md를 먼저 읽고, 브랜치 feat/kotlin-harness에서
"다음에 할 일"부터 진행해. 1~5단계와, 7단계 중 게임 없이 할 수 있는 것은 끝났어. 6단계(전체 스캔)와 실제 게임 확인은
시작하기 전에 나한테 먼저 말해. 진행도와 이슈는 묻지 않아도 중간중간 짧게 알려줘. 단계마다 전체 시험과 검토를 하고 이 파일을 갱신해. 커밋과 푸시는 내가 말할 때만 해.
```

## 단계

| 단계 | 상태 |
|---|---|
| 1. 규약, 규칙, 가짜 모델 | 끝 |
| 2. 전투 (`act`) | 끝. 전체 시험 1,330개, 실패 0, 건너뜀 153 |
| 3. 파티 (`lookFor`, `party`) | 끝. 전체 시험 1,347개, 실패 0, 건너뜀 153. 옛 코드의 답 118가지와 같음 |
| 4. 육성 (`next`) | 끝. 전체 시험 1,366개, 실패 0, 건너뜀 153. 옛 코드의 기록 495가지와 같음 |
| 5. 하네스가 모델을 직접 쓰면 실패하는 시험, 모델 폴더 나누기 | 끝. 전체 시험 1,369개, 실패 0, 건너뜀 153. 일부러 어기면 시험이 실패하는 것도 확인 |
| 6. 전체 스캔 안정화 | 게임 점검이 끝난 뒤, 실제 게임으로 |
| 7. 파이썬 전용 기능을 코틀린으로 | 게임 없이 할 수 있는 것은 끝. 앱 빌드됨. 전체 시험 2,314개(`scripts` 2,246, `app` 50, `prefs` 18), 실패 0, 건너뜀 20(모두 실제 게임이 필요한 `LiveGameTest`). 파이썬 시험 3,310개 통과, 건너뜀 3. 실제 게임 확인과 파이썬 지우기가 남음 |

## 다음에 할 일

1. **실제 게임으로 확인**(시작하기 전에 사용자에게 말합니다): 6단계 전체 스캔, 그리고 이번에 만든 것 전부. 고른 퀘스트 반복, 멈추는 조건, 로딩 화면, 모르는 화면 저장, 스캔에서 바뀐 점, 계정 내보내기, 안전 울타리.
2. **사용자가 정할 것:** 사과 N개 남기기, 클래스나 예장으로 프렌드 고르기, 인연 10에서 멈추기, 원하는 파티 넣기, 시험 실행(dry run), 게임 다시 켜기, PC 화면과 MCP 도구를 계속 둘지.
3. 1번에서 확인한 것부터 파이썬을 묶음별로 지웁니다(`harness_plan/gap.json`의 15번). `compare_account`는 게임을 조작하는 파이썬과 함께 지웁니다.

## 7단계에서 만든 것

| 기능 | 어디 |
|---|---|
| 고른 퀘스트를 모델이 반복해서 돌기. 시트의 "횟수", 0이면 AP가 떨어질 때까지. 새 예장이나 첫 보상이 나오면 멈춤 | `fgagent/AiFarm.kt` |
| 모르는 화면에서 멈추면 스크린샷을 폰에 저장(최근 것 몇 장만) | `fgagent/LostScreen.kt`, 앱의 `util/KeptScreens.kt` |
| 앱을 꺼도 남는 기록. `fgagent/log/run.log`, 1MB를 넘으면 `run-before.log`로 넘김. `python -m harness.checks log`가 읽음 | 앱의 `util/RunLog.kt` |
| 로딩 화면을 알아보고 기다리기 | `fgagent/LoadingScreen.kt` |
| 내 서번트의 어펜드 2(시작 NP)와 5(재사용 시간)를 전투 상태에 반영. 규약의 모양은 그대로 | `ai/AppendSkills.kt`, `fgagent/BattleMemory.kt` |
| 스캔 뒤 새로 생기거나 자란 서번트를 알려 주기 | `account/ServantChange.kt` |
| 계정 내보내기: 앱의 설정 > 계정 내보내기, PC에서 `python -m harness.app_account 파일 my_roster.json` | `LaplaceApi.kt`, `harness/app_account.py` |
| 앱 화면의 원본을 `android/app/src/main/assets/laplace`로 옮김. `harness/ui`와 `port_ui`는 없앰. PC 화면도 이 폴더를 씀 | `harness/app.py`, `draw_ui.py`, `draw_circles.py` |
| 남길 파이썬이 게임을 조작하는 코드를 부르지 않게 나눔. 어기면 `tests/test_kept_modules.py`가 실패 | `harness/party_plan.py`, `harness/compare_account.py` |

## 알아 둘 것

- **모델 폴더:** `ai/laplace`, `ai/sheba`, `ai/trismegistus`. 밖에서 직접 쓰면 `BoundaryTest`가 실패합니다. 앱의 예외 파일은 그 시험의 `ALLOWED`에 있습니다.
- **시험을 빨리 돌리는 법:** Gradle init 스크립트로 `maxParallelForks`를 8로 주면 20분대가 7분으로 줄어듭니다(집 데스크톱). 저장소 설정은 바꾸지 않았습니다.
- **안전 울타리:** `scripts/safety/TapFence.kt`. 패배 화면에서는 철수만, AP 창에서는 성정석 줄만 빼고 누를 수 있습니다. 막으면 실행이 끝납니다. 실기 시험 도구 `LivePhone`도 같은 울타리를 지납니다. 어떤 사과를 먹을지는 보지 않습니다(`gap.json`과 다른 점). 남는 위험은 [`fence.md`](harness_plan/fence.md)에 있습니다.
- **달라진 동작(의도함):** 모델 입력을 만들다 오류가 나면 자동 진행이 끝나는 대신, 그 턴은 우선순위로 카드를 치고 계속합니다.
- **드문 차이(파티):** 방금 키운 서번트가 후열에 있고 같은 파티를 가진 프렌드가 둘이면, 버튼에는 "그대로", 기록에는 "바꿈"으로 나올 수 있습니다. 파티 화면에 모르는 서번트까지 있으면 다른 파티를 고를 수도 있습니다.
- **파티 기록:** `android/scripts/src/test/resources/party/story_parties.txt`는 옛 코드의 답입니다. 시험이 틀리면 이 파일이 아니라 코드를 고칩니다. 모델이나 게임 데이터를 바꿨을 때만 다시 만듭니다.
- **육성 기록:** `android/scripts/src/test/resources/growth/comeback.txt`도 같은 규칙입니다.
- **드문 차이(육성):** 이긴 뒤 육성하는 도중 화면을 놓치면, 모델 쪽 `GrowthDecider`가 그 서번트를 계속 기억해서 다음에 누구를 먼저 키울지가 예전과 다를 수 있습니다. 코드를 읽고 찾은 것이고 시험에서 나온 적은 없습니다.
- **6단계에서 볼 것(육성):** `RaiseWalk.raise`는 확인 창이 떴는지 보지 않고 정해진 자리를 누릅니다. 종화나 QP가 없을 때, 성배로 한도를 올린 서번트일 때 게임이 어떻게 되는지 실제 게임에서 확인해야 합니다.
- **메모리 부족:** 전체 시험이 `Java heap space`로 한 번 멈췄고, 다시 돌리니 통과했습니다. 시험의 mock이 받은 질문을 모두 쌓아 둔 것이 원인으로 보여, 사례마다 비우게 고쳤습니다. 긴 시험에서는 모델을 mock으로 만들지 않습니다.
- **빌드:** 집 데스크톱에서 `app`까지 빌드되고 Hilt 연결도 됩니다. 처음 빌드할 때 고칠 것은 없었습니다. `spotlessCheck`도 통과합니다. 회사 PC에는 SDK 37.1이 없습니다(2026-12-29 결정: 받자고 다시 묻지 않습니다).
- **화면 자료:** `battle-hud`, `menus`, `account`는 집 데스크톱의 `android/scripts/src/test/resources`에 있습니다. 실제 계정의 화면이라 깃에 올리지 않습니다(`.gitignore`에 있음). 일부가 옛것이라 `.claude/worktrees/sheba-quests`에 있던 더 새 그림 21장과 목록 4개로 바꿨습니다. 다른 곳에 백업은 없습니다. 이 자료로 건너뛰던 시험을 모두 돌렸고, 안전 울타리는 저장된 어떤 화면도 잘못 막지 않았습니다.
- **로스터의 마스터 예장:** 파이썬 스캔이 `mystic_codes`를 넣은 `roster.json`은 `trismegistus.orchestrator.load_account`가 거절합니다. 모델 쪽이라 고치지 않았고, `app_account`는 그 항목을 빼고 씁니다.
- **치명타 확률:** 카드마다 얼마인지는 파이썬도 앱도 화면에서 읽지 않고 스타를 고르게 나눕니다. 둘이 같아서 고칠 것이 없습니다.
- **남겨 둔 것:** `ServantTables`가 아직 모델의 크기(338, 56)를 확인합니다. 육성과 파티의 파이썬 코드(`growth`, `story_party`)는 모델 폴더로 옮기지 않았습니다.
- 파이썬 하네스는 화면 자료와 실제 게임으로 확인하기 전에는 지우지 않습니다.
