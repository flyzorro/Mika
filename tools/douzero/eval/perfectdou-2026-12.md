# PerfectDou 接入前核查，2026-12-01

**停止接入。** 官方编译编码器在三个座位都读取并遍历另外两家的逐家剩余手牌 `infoset.all_handcards[seat]`。`Advisor.act` 从可见牌和历史重建局面，`deal()` 只按剩余张数和未出的底牌给未知牌分座。这份逐家手牌是假手牌，触发了任务规定的停止条件。

## 实测

用 Linux amd64、Python 3.7.17、numpy 1.21.6 和 onnxruntime 1.7.0，运行任务提供的 PerfectDou `5944049` 制品。`shasum -a 256` 核对了三份 ONNX 的前 16 位。

| 文件 | SHA-256 前 16 位 |
| --- | --- |
| `landlord.onnx` | `f0b7d00830416be5` |
| `landlord_down.onnx` | `c7c19f44961dc2c9` |
| `landlord_up.onnx` | `74a8e25e01916272` |

先用代理拒绝读取 `all_handcards`。地主编码在 `encode.py:704` 抛出 `AssertionError: all_handcards`，下家和上家分别在 `encode.py:839`、`encode.py:837` 抛出同样的错误。再仅替换 `all_handcards` 的映射，记录逐家取值，并单独禁止每家的牌列表迭代。三座都在两次迭代探测里触发异常。原样输出如下。

```text
landlord: all_handcards keys ['landlord_up', 'landlord_down']
  landlord_up: encoder iterated the cards in this seat
  landlord_down: encoder iterated the cards in this seat
landlord_down: all_handcards keys ['landlord_up', 'landlord']
  landlord_up: encoder iterated the cards in this seat
  landlord: encoder iterated the cards in this seat
landlord_up: all_handcards keys ['landlord_down', 'landlord']
  landlord_down: encoder iterated the cards in this seat
  landlord: encoder iterated the cards in this seat
```

补查只改变 `all_handcards` 的隐藏余牌分配，固定剩余张数、两家牌并集、可见底牌、历史和当前玩家手牌。在 30 副随机对局的 1,684 个局面里，22,174 次有效换分均未改变传给 ONNX 的 `x_no_action` 或 `legal_actions_arr`。另对每座首个局面做一次换分和实际前向，三次 `action_logit` 均逐元素相同。停止依据是已证实的逐家手牌读取。

## 复现

从仓库根目录运行。容器只读挂载官方仓库，仅运行编码探针，不监听端口。

```sh
baseline=/Users/zky/code/mika/tools/douzero/baselines/perfectdou
docker build --platform linux/amd64 -t mika-perfectdou-audit - <<'DOCKERFILE'
FROM python:3.7-slim
RUN pip install --no-cache-dir numpy==1.21.6 onnxruntime==1.7.0
DOCKERFILE

awk '/^```python$/{probe=1; next} /^```$/{probe=0} probe' \
  tools/douzero/eval/perfectdou-2026-12.md |
  docker run --rm -i --platform linux/amd64 \
    -v "$baseline:/baseline:ro" -w /baseline -e PYTHONPATH=/baseline \
    mika-perfectdou-audit python -u -
```

```python
import random

from perfectdou.env.encode import encode_obs_landlord, encode_obs_peasant
from perfectdou.env.game import GameEnv

seats = ('landlord', 'landlord_down', 'landlord_up')
deck = [rank for rank in range(3, 15) for _ in range(4)] + [17] * 4 + [20, 30]
rng = random.Random(20261201)
rng.shuffle(deck)


class Player:
    def act(self, info):
        return rng.choice(info.legal_actions)


class HandRead(Exception):
    pass


class HiddenHand(list):
    def __iter__(self):
        raise HandRead('encoder iterated the cards in this seat')


class AuditedHands:
    def __init__(self, hands, reject=None):
        self.hands = hands
        self.reject = reject
        self.reads = []

    def __getitem__(self, seat):
        self.reads.append(seat)
        return HiddenHand(self.hands[seat]) if seat == self.reject else self.hands[seat]


env = GameEnv({seat: Player() for seat in seats})
env.card_play_init(dict(landlord=sorted(deck[:20]), landlord_down=sorted(deck[20:37]),
                        landlord_up=sorted(deck[37:]), three_landlord_cards=sorted(deck[17:20])))
for seat in seats:
    info = env.game_infoset
    assert info.player_position == seat
    encode = encode_obs_landlord if seat == 'landlord' else encode_obs_peasant
    hands = info.all_handcards
    info.all_handcards = AuditedHands(hands)
    encode(info)
    reads = info.all_handcards.reads
    print(f'{seat}: all_handcards keys {reads}', flush=True)
    assert set(reads) == set(seats) - {seat}
    for hidden_seat in reads:
        info.all_handcards = AuditedHands(hands, hidden_seat)
        try:
            encode(info)
        except HandRead as exc:
            print(f'  {hidden_seat}: {exc}', flush=True)
        else:
            raise AssertionError(f'{hidden_seat}: did not iterate hand')
    info.all_handcards = hands
    env.step()
```

## 交付状态

| 项目 | 状态 |
| --- | --- |
| amd64 容器内原始编码器和 ONNX | 加载并运行 |
| HTTP 侧车、`/act` 接入、TDD 红绿记录 | 命中停止条件，未开始 |
| 带残局搜索的配对胜率差、95% CI、分座位得分 | 未评测 |
| 纯模型配对胜率差、95% CI、分座位得分 | 未评测 |
| 每手耗时、侧车延迟 | 未测量 |

仅提交本报告。核查前后，3426 均由同一进程 PID `39648` 监听。
