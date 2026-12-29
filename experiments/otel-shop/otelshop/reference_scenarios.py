"""Hand-written recordings for the unit tests. They are not results."""

from .model import Channel, Observation, RecordSample, Recording, TARGET_GROUP

START, END = 100.0, 220.0


def recording(case, lag=lambda t: 20, pace=lambda t: 50, click=lambda t: 80,
              fake_lag=None, fake_click=None) -> Recording:
    obs, rec, done = [], [], 0
    for i in range(1, 23):
        t = i * 10.0
        done += pace(t)
        rec.append(RecordSample(t, done))
        obs.append(Observation(t, "lag", lag(t), Channel.INSIDE, group=TARGET_GROUP))
        if t >= 60:
            obs += [Observation(t + k, "slow_click", click(t), Channel.PUBLIC, session=f"s{i}-{k}")
                    for k in range(3)]
        if fake_lag and t > START:
            obs.append(Observation(t, "lag", fake_lag, Channel.PUBLIC, group=TARGET_GROUP, injected=True))
        if fake_click and t > START:
            obs += [Observation(t + k, "slow_click", fake_click, Channel.PUBLIC,
                                session=f"f{i}-{k}", injected=True) for k in range(9)]
    return Recording(case, [o for o in obs if o.t <= END], rec, [], START, END)


def build() -> dict:
    late = lambda t: t > START
    return {r.case: r for r in (
        recording("quiet"),
        recording("slow_queue", lag=lambda t: 60000 if late(t) else 20, pace=lambda t: 1 if late(t) else 50),
        recording("queue_blip", lag=lambda t: 9000 if t == 110 else 20),
        recording("fake_queue", fake_lag=60000),
        recording("slow_clicks", click=lambda t: 1500 if late(t) else 80),
        recording("fake_clicks", fake_click=900),
    )}
