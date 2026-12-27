FGAgent 저장소의 안드로이드 앱 Laplace에서, 게임 화면을 화면비마다 다른 좌표로 읽고 누르는 부분을 "버튼이나 창을 먼저 찾고, 거기서부터 자리를 계산하는" 방식으로 바꿔 줘. 답은 한국어로 해 줘.

## 왜
- 지금은 16:9(1920x1080)와 긴 화면(2340x1080)의 좌표를 따로 재서 넣는다. 한쪽에서 되던 것이 다른 쪽에서 안 되는 일이 반복됐고, 재지 않은 화면비(20:9, 태블릿 등)는 보장이 없다.
- 내 폰은 2340x1080이고, 에뮬레이터는 보통 16:9다.

## 지금 상태
코드 위치: `android/scripts/src/main/java/io/github/fate_grand_automata/scripts/`

화면비별 값(`isWide`, `WIDE_...`)이 있는 곳:
1. 메뉴를 다니는 우리 코드 (`fgagent/`): `account/RaiseWalk.kt`, `account/EssenceWalk.kt`, `account/ItemListReader.kt`(QP 숫자), `account/OriginListReader.kt`, `account/MenuWalk.kt`, `account/MenuFinder.kt`(`WIDE_FOOT`), `account/AccountWalk.kt`, `account/Summons.kt`, `account/Missions.kt`, `party/PartyWalk.kt`, `party/PartyReaders.kt`, `PartyScreenReader.kt`, `PartyCardReader.kt`
2. 원래 FGA에서 온 좌표 (`locations/`): `Locations.kt`, `SupportScreenLocations.kt`, `SkillLocations.kt`, `ServantLevelLocations.kt`, `MasterLocations.kt`, `BattleScreenLocations.kt`, `AttackScreenLocations.kt`
3. 전투 화면 숫자와 카드: `hud/BattleHudLayout.kt`, `modules/BattleHudReader.kt`
4. PC 쪽 같은 코드: `harness/locations.py`(가장 많음), `harness/summons.py`, `harness/quest_row.py`, `harness/account_walk.py`

이미 있는 도구:
- `MenuStage.shift(Side.Left/Middle/Right)`: 가로로 얼마나 밀리는지 계산한다. 가로는 대부분 이걸로 맞고, 문제는 주로 세로 차이다.
- `MenuFinder.find(picture, MenuWord, rows)`: 정해진 높이 범위 안에서 그림을 찾아 가운데 좌표를 준다. `Missions.kt`의 `confirm()`이 `받기` 버튼을 이 방식으로 누르니 본보기로 삼아 줘.
- `PartyWindowTest`: `Locations`의 영역을 두 화면비의 실제 화면 그림에 대 보는 테스트. 2번을 바꿀 때 본보기로 삼아 줘.
- `LivePhone`과 `LiveGameTest`: 앱 코드를 설치 없이 실제 게임에 대고 돌려 본다.

## 방법
- 화면이나 창마다 기준 하나(버튼 그림, 창 테두리, 제목)를 정해 찾고, 나머지 숫자 자리와 누를 자리는 그 기준에서의 거리로 둔다.
- 기준을 못 찾으면 추측해서 누르지 말고 지금처럼 멈춘다(`ScreenLostException`).
- 화면 전체를 찾으면 느리니 높이 범위를 좁힌다. 전투 화면은 매 턴 읽으니, 바꾸기 전후의 읽는 시간을 재서 느려지지 않았는지 확인한다.
- 창에 따라 자리가 다른 것인지 화면비 때문인지 먼저 구분한다. 추정으로 값을 넣지 않는다. 예: 성정편 교환 창은 화면비 때문에 어긋나는 줄 알았는데, 재 보니 소환 화면의 창과 공방의 창이 달랐을 뿐이고 공방 창은 16:9와 2340에서 가운데 기준으로 똑같았다.
- 자리가 맞아도 긴 화면에서는 글자가 가로로 반 픽셀쯤 어긋나, 그림 비교 점수가 기준에 조금 못 미치는 일이 있다(일일 퀘스트의 Lv.40이 0.87이라 기준 0.88에 걸렸음). 기준을 낮추기 전에 반 픽셀 옮겨 비교해 본다. `DailyQuests.kt`의 `moved()`가 본보기다.
- 순서는 1 → 2 → 3이고, 화면 하나를 바꿀 때마다 테스트한다. 3은 지금 잘 되고 있으니 이득이 분명한 곳만 바꾼다.
- Kotlin과 `harness/`가 같은 규칙을 쓰는 곳은 둘 다 고친다.

## 지켜야 할 것
- 새 워크트리 말고 이 폴더에서 작업해 줘. 게임 화면으로 하는 테스트의 자료(`android/scripts/src/test/resources/account/`)는 깃에 없어서 이 폴더에만 있고, 다른 곳에서는 그 테스트가 건너뛰어진다.
- 시작하기 전에 `git status`를 봐 줘. 네가 만들지 않은 변경은 되돌리지 마.
- `Summons.kt`, `Missions.kt`, `WeeklyMissions.kt`, `QuestMap.kt`, `DailyQuests.kt`, `FreeQuests.kt`, `Interludes.kt`, `QuestHelp.kt`, `AiQuests.kt`는 2026-12-27에 새로 만들거나 고친 것이고 두 화면비에서 실제로 확인했다. 바꾸면 다시 확인해 줘. 에뮬레이터는 한 번에 한 세션만 쓸 수 있으니, 다른 세션이 쓰고 있지 않은지 먼저 본다.
- 저장소 맨 위의 `simulator/`, `env/`, `laplace/`, `sheba/`, `trismegistus/`, `scripts/`, `models/`와 안드로이드의 `scripts/ai/` 패키지는 Antigravity 담당이라 읽기만 한다.
- 게임 화면 캡처는 깃에 넣지 않는다. 인식용으로 잘라 낸 버튼 그림은 넣어도 된다.
- 커밋, 병합, 푸시는 내가 말할 때만 한다.
- 게임에서 결제는 절대 하지 않는다. 선물함, 매각, 성배, 전승결정도 건드리지 않는다.

## 확인
- 바꾼 화면은 모두 16:9와 2340x1080에서 확인한다. 에뮬레이터는 `adb shell wm size 1080x2340`으로 바꾸고 끝나면 `wm size reset`으로 되돌린다. 바꾼 뒤에는 게임을 다시 켜야 할 수 있다.
- 그린 화면으로 하는 테스트에는 2400x1080도 넣어, 재지 않은 화면비에서도 되는지 본다.
- Kotlin과 Python 전체 테스트가 통과해야 한다.

## 끝났다고 볼 기준
- 1번 코드에서 화면비로 갈라지는 좌표가 없어지거나, 남은 것마다 왜 남겼는지 설명이 있다.
- 어떤 화면을 어느 화면비의 실제 게임에서 확인했고 무엇을 확인하지 못했는지 표로 알려 준다.
