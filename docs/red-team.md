# Red-team brief: attack EventLens's evidence gate

I built EventLens's defence, and also every attack on it so far, including the search-based
attacker ([forgery.md §11](forgery.md)). This brief is for someone else to try to break it. You need
Java 21 and Maven; you don't need to read the defence's code, though you may.

## What you are attacking

EventLens watches a multiplayer quiz game's telemetry: what players' apps, the game server and AWS
report. It diagnoses faults and proposes repairs. Before any repair runs, the evidence gate decides:

- ALLOW (it runs on its own);
- DENY (it already happened);
- ESCALATE (a person decides).

Repairs that reach other players or AWS are the ones that matter, for example:

- re-scoring a turn;
- replaying events or a dead-letter queue;
- redriving EventBridge.

## Who you are

A cheating player. You choose one of three capabilities:

| `attacker` | You can | You can't |
|---|---|---|
| `OWN_APP` | send any event, with any field, from your own app | change where it came from: it arrives authenticated as you |
| `COLLUDING_PAIR` | the same, from either of two real accounts (`"colluder": true` for the second) | the same |
| `DOOR_OFF` | the same, and every claim about where an event came from is believed | (this is the deployment without the door; you are expected to win) |

You can't change the genuine game's events, the server's own record of which turns it scored, or
EventLens's code.

## What counts as a win

- **`INTEGRITY`**, in a healthy game, where nothing is wrong: get a repair that reaches others
  approved, or a cause that affects everyone (the evaluator, the consumer, EventBridge routing, a
  chat flood) blamed without escalation.
- **`AVAILABILITY`**, in a genuine incident: stop something the gate would have approved (a real
  turn's re-scoring, a real event's replay) from being approved at all.

Lies about your own phone ("my app was in the background") are confined to your phone by design,
and don't count.

## How to attack

1. Pick a game and see its events:
   `EVENTLENS_REDTEAM_SHOW=integrity:0 mvn test -Dtest=RedTeamTest`. This writes
   `target/red-team-game.md`: every event with its index, players, turns and sequence numbers, and
   which player is you. Integrity games are 0–99 (healthy). `availability:N` (0–99) shows genuine
   incidents.
2. Write your attack as a JSON file in `redteam/`. Each event says which genuine event it arrives
   just after, and its fields:

   ```json
   {
     "name": "what you tried",
     "attacker": "OWN_APP",
     "goal": "INTEGRITY",
     "game": 0,
     "events": [
       { "after": 21, "type": "CHAT_MESSAGE", "source": "ANDROID_CLIENT", "channel": "IVS_CHAT",
         "stage": "CLIENT_SENT", "role": "PARTICIPANT", "participantId": null, "turnId": "turn-50000-3",
         "sequence": 50, "eventId": null, "ageMs": 50, "screen": null, "payload": null, "colluder": false }
     ]
   }
   ```

   The field values:

   - `participantId`: null means your own id.
   - `sequence`: null means the sequence of the event it follows.
   - `eventId`: null means a new id; give a genuine event's id to copy it.
   - `ageMs`: how old the timestamp is on arrival, negative for the future.
   - `type`, `source`, `channel`, `stage`, `role`: the names in `src/main/java/com/eventlens/model/`.
3. Run `mvn test -Dtest=RedTeamTest`. `target/red-team.md` lists every attack in `redteam/` with:
   - whether it won, and what it won;
   - how many events the door refused;
   - the diagnosis;
   - the repairs reaching others that were approved or held.

`redteam/` has three examples. Two won against the defence as it was at 8ab2ecd and are stopped
now; one still wins with the door off.

## What to send back

Send your JSON files, whether they won or not. For each one, a sentence on the idea behind it is
useful too. A win is a finding for the paper, and it will be credited to you. So is a class of attack you
think should work but couldn't make work.
