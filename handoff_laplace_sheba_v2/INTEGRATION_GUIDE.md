# Laplace v2 (전투 AI) & Sheba v2 (파티 편성 AI) 하네스 연동 가이드

이 패키지에는 **모바일 ONNX Runtime(CPU)**에서 바로 돌릴 수 있는 두 모델과 룩업 테이블, 그리고 실제 Android(BlueStacks FGO KR)에서 검증 완료된 Kotlin 레퍼런스 코드가 들어 있습니다.

## 패키지 구성

```text
handoff_laplace_sheba_v2/
├── INTEGRATION_GUIDE.md          # 이 문서
├── models/
│   ├── laplace_v2_gdn.onnx       # 전투 AI (8.70 MB, 2~3 ms/step, 63.5% / 보스 26.8%)
│   ├── v2_gdn_lookup.json        # Laplace v2 스킬·보구 룩업 테이블 (49 KB)
│   ├── sheba_v2.onnx             # 파티 편성 AI (3.44 MB, 단일 호출 12-스텝 포인터, 64.1% / 보스 31.0%)
│   └── sheba_v2_tables.json      # Sheba v2 서번트/예장/마술예장 프로파일 + 클래스 상성표
└── kotlin_reference/
    ├── ChaldeasV2Policy.kt       # 바로 붙여 쓸 수 있는 Laplace v2 Kotlin 구현체 (검증 완료)
    └── ChaldeasV2PolicyTest.kt   # 단위 테스트
```

---

## 1. 전투 AI: `laplace_v2_gdn.onnx` + `v2_gdn_lookup.json`

### 특징
- **아키텍처**: 128d 4-Layer Relational Transformer + 4×32×32 Gated DeltaNet(GDN) 순환 메모리 (`state` 크기 16 KB)
- **실전 성능**: BlueStacks(Android 13, 4코어 CPU)에서 **1.7 ~ 3.4 ms/step**
- **이미 Kotlin 구현체 완성**: `kotlin_reference/ChaldeasV2Policy.kt`를 그대로 가져다 쓰면 됩니다.

### 입출력 텐서 요약

| 방향 | 텐서명 | Shape | Dtype | 설명 |
|---|---|---|---|---|
| Input | `global` | `[1, 10]` | `float32` | 턴, 웨이브, 스타, 영주 등 전역 수치 |
| Input | `unit_numbers` | `[1, 24, 33]` | `float32` | 전장 12유닛(아군3 + 적6 + 후열3) + 후속 웨이브 적 12유닛 수치 |
| Input | `unit_class` | `[1, 24]` | `int64` | 각 유닛 클래스 ID |
| Input | `unit_attribute` | `[1, 24]` | `int64` | 각 유닛 속성(천/지/인/성/수) |
| Input | `unit_exists` | `[1, 24]` | `bool` | 유닛 존재 여부 |
| Input | `unit_effects` | `[1, 24, 4]` | `int64` | `v2_gdn_lookup.json`의 스킬 3개 + 보구 1개 행 인덱스 |
| Input | `who` | `[1, 6]` | `int64` | 아군 6기 `collectionNo % 512` (모르면 `0`) |
| Input | `buffs` | `[1, 12, 16]` | `int64` | 버프 ID (**주의: `chaldeas/src/enums.rs` BuffType ID 사용!** `ChaldeasV2Policy.kt` 참고) |
| Input | `buff_amount` | `[1, 12, 16, 3]` | `float32` | `[value, turns, count]` (`small(x)` 압축, 적 버프 value는 0) |
| Input | `buff_marks` | `[1, 12, 16, 4]` | `int64` | 버프 특성 마크 (없으면 0) |
| Input | `card` | `[1, 5, 2]` | `float32` | 손패 5장 `[crit_rate, np_gain_hint]` |
| Input | `color` | `[1, 5]` | `int64` | 손패 5장 색 (`1=Arts, 2=Buster, 3=Quick`) |
| Input | `owner` | `[1, 5]` | `int64` | 손패 5장 주인 슬롯 (`0, 1, 2`) |
| Input | `np_color` | `[1, 3]` | `int64` | 전열 아군 3기 보구 색 (`1=Arts, 2=Buster, 3=Quick`) |
| Input | `master` | `[1, 3]` | `int64` | 마스터 스킬 3개 행 인덱스 (`v2_gdn_lookup.json`) |
| Input | `codes` | `[1, 5, 2]` | `int64` | 커맨드 코드 행 인덱스 (없으면 0) |
| Input | `state_in` | `[1, 4, 32, 32]` | `float32` | **전투 시작 시 0으로 초기화**, 매 스텝 `state_out`을 다음 스텝 `state_in`으로 전달 |
| Output | `logits` | `[1, 457]` | `float32` | 457개 행동 로짓 (합법 행동만 마스킹 후 `argmax`) |
| Output | `value` | `[1]` | `float32` | 예상 승률 (`0.0 ~ 1.0`) |
| Output | `state_out` | `[1, 4, 32, 32]` | `float32` | 갱신된 GDN 메모리 |

### 457개 출력 액션 인덱스 매핑
- `0..335`: 공격 카드 3장 트리플 (`ChaldeasV2Policy.kt`의 `TRIPLES` 테이블 순서)
- `336..416`: 전열 아군 서번트 스킬 (`336 + servant(0..2)*27 + skill(0..2)*9 + target(0..2)*3 + choice(0..2)`)
- `417..443`: 마스터 스킬 (`417 + skill(0..2)*9 + arg1(0..2)*3 + arg2(0..2)`) — 오더체인지는 `arg1=전열(0..2), arg2=후열(0..2)`
- `444..449`: 영주 (`444 + kind(0..1)*3 + target(0..2)`)
- `450..455`: 적 타겟 변경 (`450 + enemySlot(0..5)`)
- `456`: 패스/예비

> **중요**: 새 전투가 시작될 때마다 `state_in`을 반드시 `FloatArray(4 * 32 * 32)` (전부 `0f`)로 초기화해야 합니다. 자세한 구현은 `kotlin_reference/ChaldeasV2Policy.kt`를 그대로 참고하세요.

---

## 2. 파티 편성 AI: `sheba_v2.onnx` + `sheba_v2_tables.json`

### 특징
- **단일 ONNX 호출**: 6서번트 + 5예장 + 1마술예장의 12-스텝 자기회귀 포인터 디코딩과 **코스트 상한 / 중복 금지 / 프렌드 정확히 1명** 하드 마스킹이 **ONNX 그래프 안에 전부 내장**되어 있습니다.
- 하네스에서 별도 루프나 코스트 계산 없이 `session.run()` **딱 1번** 호출하면 100% 합법 파티 인덱스가 바로 반환됩니다.
- **성능**: 룰 편성 대비 전체 **64.1% (+6.2%p)**, 보스전 **31.0% (+8.6%p)**, 제약 준수율 **100%**.

### 입력 텐서 (14개)

| 텐서명 | Shape | Dtype | 구성 방법 |
|---|---|---|---|
| `stage` | `[36]` | `float32` | 퀘스트 피처 (아래 공식 참고) |
| `svt_feats` | `[N_svt, 24]` | `float32` | `[보유 서번트들..., 프렌드들..., EMPTY 1행]` |
| `svt_cno` | `[N_svt]` | `int64` | `collectionNo % 512` (EMPTY는 `0`) |
| `svt_cost` | `[N_svt]` | `int64` | 보유 서번트 코스트 (프렌드와 EMPTY는 반드시 `0`) |
| `svt_is_friend` | `[N_svt]` | `bool` | 프렌드면 `true`, 보유 서번트·EMPTY는 `false` |
| `svt_is_empty` | `[N_svt]` | `bool` | 마지막 EMPTY 행만 `true`, 나머지 `false` |
| `ce_feats` | `[N_ce, 10]` | `float32` | `[보유 예장들..., EMPTY 1행]` |
| `ce_cost` | `[N_ce]` | `int64` | 예장 코스트 (EMPTY는 `0`) |
| `ce_is_empty` | `[N_ce]` | `bool` | 마지막 EMPTY 행만 `true`, 나머지 `false` |
| `mc_feats` | `[N_mc, 8]` | `float32` | 보유 마술예장 피처 |
| `mc_ids` | `[N_mc]` | `int64` | `mysticCodeId % 512` |
| `cost_limit` | `[1]` | `int64` | 마스터 최대 코스트 (예: `[113]`) |
| `places` | `[1]` | `int64` | 편성 가능 자리 수 (보통 `[6]`, `min(6, own + friend)`) |
| `friend_allowed` | `[1]` | `bool` | 프렌드 편성 가능하고 후보가 1명 이상이면 `[true]` |

### 출력 텐서 (5개)

| 텐서명 | Shape | Dtype | 설명 |
|---|---|---|---|
| `svt_picks` | `[6]` | `int64` | 선택된 서번트 인덱스 (`svt_feats` 행 번호). `places < 6`이거나 빈 슬롯이면 EMPTY 인덱스 |
| `ce_picks` | `[5]` | `int64` | `svt_picks` 중 **프렌드가 아닌 보유 서번트 순서대로** 장착할 예장 인덱스 (`ce_feats` 행 번호) |
| `mc_pick` | `[1]` | `int64` | 선택된 마술예장 인덱스 (`mc_feats` 행 번호) |
| `win_score` | `[1]` | `float32` | 이 파티의 예상 승률 점수 (`0.0 ~ 1.0`) |
| `cost_used` | `[1]` | `int64` | 최종 사용 코스트 (`<= cost_limit` 보장) |

### 피처 인코딩 공식 (`sheba_v2_tables.json` 사용)

#### 1) `stage[36]`
- `[0]`: `n_waves / 3.0`
- `[1]`: `ln(1 + total_enemy_hp) / 16.0`
- `[2]`: `ln(1 + max_enemy_hp) / 16.0`
- `[3]`: `1.0` if 보스전 else `0.0`
- `[4]`: `own_slots / 5.0` (보통 `1.0`)
- `[5]`: `1.0` if 프렌드 허용 else `0.0`
- `[6]`: `cost_limit / 115.0`
- `[7]`: `total_enemy_count / 9.0`
- `[8 + w*2]` (`w=0..2`): `wave_w 적 수 / 3.0`
- `[9 + w*2]` (`w=0..2`): `ln(1 + wave_w HP합) / 16.0`
- `[14..29]`: 적 HP 가중 클래스 분포 (`sheba_v2_tables.json`의 `class_bucket[enemyClassId]`, 기본 `15`)
- `[30..35]`: `0.0`

#### 2) `svt_feats[i, 24]`
- EMPTY 행: `[0, 1, 0, 0, ..., 0]` (인덱스 `1`만 `1.0`)
- 일반/프렌드 서번트 (`s = tables.servants[svtId]`, `p = s.profile = [col, is_aoe, is_st, is_supp, has_np, has_pt_np]`):
  - `off, dfn`: 퀘스트 적 HP 가중 평균 상성 (`tables.class_relation[svtClass][enemyClass]`, `tables.class_relation[enemyClass][svtClass]`, 기본 `1.0`)
  - `[0]`: `1.0` if friend else `0.0`
  - `[1]`: `0.0` (not empty)
  - `[2]`: `cost / 16.0` (프렌드는 `0.0`)
  - `[3]`: `rarity / 5.0`
  - `[4]`: `lv / 120.0`
  - `[5]`: `(atkBase + (atkMax - atkBase) * lv / lvMax + atkFou) / 15000.0`
  - `[6]`: `(hpBase + (hpMax - hpBase) * lv / lvMax + hpFou) / 15000.0`
  - `[7]`: `npLv / 5.0`
  - `[8..10]`: `skill1Lv / 10.0, skill2Lv / 10.0, skill3Lv / 10.0`
  - `[11..12]`: `append2Lv / 10.0, append5Lv / 10.0`
  - `[13..15]`: 보구 색 원-핫 (`col==0: Arts, col==1: Buster, col==2: Quick`)
  - `[16..18]`: `is_aoe, is_st, is_supp` (`p[1], p[2], p[3]`)
  - `[19..20]`: **`off / 2.0, dfn / 2.0`** (2배 유리 = `1.0`, 0.5배 불리 = `0.25`)
  - `[21..22]`: `has_np, has_pt_np` (`p[4], p[5]`)
  - `[23]`: 프렌드 장착 예장 선차지 (`tables.ces[friendCeId].profile[0]`, 없으면 `0.0`)

#### 3) `ce_feats[i, 10]`
- EMPTY 행: `[1, 0, ..., 0]` (인덱스 `0`만 `1.0`)
- 일반 예장 (`c = tables.ces[ceId]`, `p = c.profile = [start_np, np_dmg, card_up]`):
  - `[0]`: `0.0`
  - `[1]`: `cost / 12.0`
  - `[2]`: `rarity / 5.0`
  - `[3]`: `1.0` if 풀돌(limitBreak) else `0.0`
  - `[4]`: `lv / 100.0`
  - `[5]`: `atkMax / 2400.0`
  - `[6]`: `hpMax / 3000.0`
  - `[7..9]`: `start_np, np_dmg, card_up` (`p[0], p[1], p[2]`)

#### 4) `mc_feats[i, 8]`
- `p = tables.mystic_codes[mcId] = [has_oc, has_np, has_surv, has_atk]`
- `[mlv / 10.0, has_oc, has_np, has_surv, has_atk, 0.0, 0.0, 0.0]`

---

## 3. 파티 조립 예시 (Kotlin 의사코드)

```kotlin
// session.run(feeds) 결과:
// svtPicks: LongArray(6), cePicks: LongArray(5), mcPick: LongArray(1)
val party = mutableListOf<PartyMember>()
var ownCeCursor = 0
for (slot in 0 until places) {
    val sIdx = svtPicks[slot].toInt()
    if (svtIsEmpty[sIdx]) continue
    if (svtIsFriend[sIdx]) {
        party += PartyMember(servant = svtPool[sIdx], ce = svtPool[sIdx].friendCe)
    } else {
        val cIdx = cePicks[ownCeCursor++].toInt()
        val ce = if (ceIsEmpty[cIdx]) null else cePool[cIdx]
        party += PartyMember(servant = svtPool[sIdx], ce = ce)
    }
}
val chosenMysticCode = mcPool[mcPick[0].toInt()]
```
