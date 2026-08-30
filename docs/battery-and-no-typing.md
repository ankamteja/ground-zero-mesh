# Two questions from the floor

Both of these came out of a judging session where another team's prototype was pressed on
battery consumption, and where the judge asked how a casualty was supposed to *type* into it.
Both are answered here with code and measurements rather than assertions, because both are
questions this design already had an opinion about.

---

## 1. "What does this do to the battery?"

### The short answer

The part that saves a life costs almost nothing and is never switched off. The part that is
expensive is switched off by a policy that can be read, argued with, and is under test.

### The three tiers, by cost

| What | When it runs | Cost |
|---|---|---|
| Danger score: 16-slot weighted projection + an EMA | Every 1.5 s, always | Arithmetic on 16 floats. Unmeasurable next to the radio. |
| Radio: BLE advertise/scan, gossip, store-and-forward | Continuously | The baseline. This is the app. |
| Camera burst | ~2 s per incident | Bounded by construction — 8 frames, then unbind. |
| On-device language model | Only when the gate allows | The one genuinely expensive thing. ~4-6 mAh per answer at our figures. |

The important structural claim: **tier 1 is never gated.** `MathEngine` projects, `DangerScore`
smooths, and the envelope goes out over the mesh before anything consults the battery. A flat
battery cannot silence a casualty. It can only decline to have a language model comment on
the result afterwards.

That ordering is enforced in `LlmAdvisor.advise`, which is called after the report is already
gone, and it is what `SlmPowerGateTest` and `LlmAdvisorTest` pin.

### What the gate actually reads

`BatteryBridge` (Android) into `BatteryState` (pure JDK, testable):

- charge level, from `EXTRA_LEVEL / EXTRA_SCALE` — the value the status bar shows;
- remaining charge in mAh, from `BATTERY_PROPERTY_CHARGE_COUNTER`;
- **capacity fade** — today's full-charge capacity against `charge_full_design` from sysfs.
  This is the "battery health" people actually mean. The platform's own health enum reports
  faults and never wear, so an eighteen-month-old pack holding 78% of its original capacity
  reads `GOOD` for its entire life;
- the platform health enum anyway, for genuine faults;
- battery temperature and `PowerManager.getCurrentThermalStatus`;
- charging state and power-save mode.

Every field a device does not report stays **null**. Nothing here substitutes a plausible
number for a missing one, because this is the one decision in the app that spends a
casualty's remaining charge.

### What it decides

`SlmPowerGate.evaluate` returns permission *and a shape*:

- **Hard floor at 8%.** Below it nothing optional runs; the rest of the charge is the radio's.
- **Escalation floor at 12%.** A node in `ALARM` may spend into the reserve — that is what a
  reserve is for — but never past a battery fault, a thermal denial, or the hard floor.
- **Reserve**, expressed in hours of radio rather than in mAh: 12 hours at an estimated 35 mA.
  A night. The interval in which a report is still worth relaying.
- **Thermal denial** at 45 °C or `THERMAL_STATUS_SEVERE`.
- **Cooldown** that scales with charge: none while comfortable, 20 s below 45%, 60 s below 22%.
- **Run shape**: `FULL` (260 tokens / 4096 ctx / 4 threads), `REDUCED` (160 / 2048 / 3), or
  `MINIMAL` (96 / 1024 / 2). A phone at 20% still answers. It answers shorter.

A refusal is not silence. The panel shows the deterministic brief with the gate's own
sentence: *"at 6% the rest of the charge is the radio's — deterministic brief only."*

### The honest part

`SLM_DRAW_MA = 700` and `MESH_IDLE_DRAW_MA = 35` are **estimates, not measurements on our
hardware**. They are documented as such in `PowerPolicy`. At those figures one generation
costs about 4-6 mAh against a pack holding thousands, which means the mAh arithmetic is a
backstop and the real protection is the floor, the thermal rule, the cooldown and the shape.
Saying the sum is doing the work would be the more impressive-sounding lie.

The gate is built so that being wrong by a factor of two changes *when* the model is skipped,
not whether the mesh survives: the reserve is in hours of radio and the floor is a percentage,
and both hold regardless.

### Measured, on a laptop CPU, against the real prompt and a real board

| model | size | wall | tok/s | verdict |
|---|---|---|---|---|
| gemma3:270m | 292 MB | — | — | returned an empty answer, every time |
| qwen2.5:0.5b | 398 MB | 12.4 s | 29 | **fabricated evidence** — disqualified |
| **qwen3:0.6b** | **523 MB** | **4.1 s** | **45** | **correct, concise, cited — ships** |
| llama3.2:1b | 808 MB | 28.8 s | — | echoed the board row verbatim |
| qwen2.5:1.5b | 986 MB | 26.0 s | 18 | correct and more fluent — the sideload upgrade |

And the exact file that ships in the APK, through llama.cpp directly: **961 ms to load, 2.4 s
to answer, 37 tok/s.**

`qwen2.5:0.5b` was disqualified for attributing one incident's evidence to another and
inventing "a voice-like spectral match" that appears nowhere on the board. A model that
invents evidence is worse than no model, because the deterministic brief it would replace is
true.

**Not yet measured on a phone.** The only Android device here is unauthorised over adb. Every
number above is a laptop CPU, and a phone will be several times slower — which is why
`ASSUMED_TOKENS_PER_SECOND` is set to 8 rather than 40.

---

## 2. "How does someone type into this?"

They do not. There is no text field on the victim screen, and that is the design rather than
an omission.

### Who the screen is for

Someone in the dark, possibly on their side, possibly injured, with gloves or wet hands or a
cracked screen, and with the fine motor control that adrenaline leaves them. A keyboard is a
device for calm people with two working hands and a stable surface.

### What the screen has instead

- **Three severity tiles**, 72 dp tall, one press.
- **One SOS button, 180 dp tall** — nearly four times Android's 48 dp minimum. A person can
  miss it by an inch and still hit it.
- **After the SOS**: *Record* and *Speak*. A press each.
- **Voice**, both directions: `SpeechRecognizer` with `EXTRA_PREFER_OFFLINE` for asking, and
  `TextToSpeech` for reading the advisory back. A responder in gloves asks out loud and is
  answered out loud.
- **One permission prompt** for everything, phrased so that declining is a real option —
  because it is: no optional sensor is required to send an SOS.

### Details that are load-bearing

- **Atkinson Hyperlegible**, bundled as a `.ttf` rather than fetched from Google Fonts.
  Designed by the Braille Institute so that `I`, `l` and `1` cannot be confused — on this
  screen those characters are node IDs and danger scores. Bundled because a downloadable font
  fetches over the network, and the failure would be silent on the one screen that has to be
  readable.
- **Colour is never the only signal.** MESH LIVE / MESH DOWN, SENT / NOT SENT — every state
  carries a word.
- **Body text starts at 17 sp**, not Material's 14 sp.
- **No Material You dynamic colour.** The SOS control is not up for negotiation with a
  wallpaper.
- **`SENT` versus `NOT SENT`** is checked against whether the envelope actually went on the
  wire. A person who pressed the button is never shown a screen implying help was called when
  nothing left the phone.

### The comparison, stated fairly

A typed interface can capture more nuance from a calm user. Ours cannot: three severity tiles
are coarser than a sentence. What ours can do is be operated by someone who cannot type,
cannot see well, and has one hand free — and it degrades to *still working* when the
microphone, the camera and GPS are all declined.

---

## 3. The follow-up question we had not answered

Raised by a background research pass, not by a judge, and worth having a reply ready for:

> *"Your battery gate creates two tiers of casualty. A phone with charge gets an AI advisory;
> a depleted one sends a bare number. You have reproduced digital inequality inside a disaster,
> at the moment equity matters most."*

The answer is that the tiers are not what they look like.

**The thing that gets someone rescued is in tier one, and tier one is never gated.** The
severity, the danger score, the evidence flags, the hop distance and the ranking are computed
and sent by every phone regardless of charge. What the gate withholds is *English prose about
a board a responder is already looking at.* A responder who receives the deterministic brief
instead of a generated paragraph has the same ranking, the same evidence and the same
recommended order — that is what `BoardView.deterministicBrief` produces, and the model is
forbidden from changing any of it.

**And the gate protects the depleted phone, not the charged one.** The phone that would have
spent 6 mAh generating a paragraph is the phone closest to going silent, and a silent node
stops relaying *other people's* reports. Refusing the model at 6% is how that casualty stays
on the mesh until morning.

The honest residue: a well-charged phone does get a more fluent explanation. We think prose
quality is the right thing to make unequal, and the ranking is the right thing to keep equal.

## 4. On novelty, stated carefully

A literature pass turned up **no published deployment or paper pairing an offline peer-to-peer
mesh with an on-device language model.** The nearest neighbours all assume a backhaul:
device-edge LLM collaboration, UAV disaster response with a vision model, federated
fine-tuning with an aggregation server.

That is a search result, not a proof. The claim to make in front of a judge is *"we could not
find prior art for this combination"*, never *"nobody has done this"* — the second is not
something a literature search can establish.

Power-aware gating of inference **does** have prior art (entropy-driven early exit,
margin-gated device-versus-edge routing, predictive early termination). Ours differs in what
it is protecting: those techniques save energy per token inside a generation, where this one
decides whether a generation happens at all, against a radio reserve measured in hours.

---

*Every claim on this page is backed by code in this repository or by a measurement recorded
in it. Where something is an estimate, it says so. The literature claims in section 4 come
from an automated research pass and their specific citations have not been verified by hand —
do not put a paper number on a slide without opening it first.*
