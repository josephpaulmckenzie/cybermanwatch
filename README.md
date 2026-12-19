# CybermanWatch

Forwards your Moto G notifications to your own private Telegram bot — read
them on your Apple Watch (Series 4) with the Mercury app — and lets you
control your phone by messaging the bot: music pause/play/skip, volume,
reply to the last message, ring/find phone, flashlight, Do Not Disturb,
dismiss notifications, your AiDot light bulbs (scenes + timers), your
Mac (via CybermanMac), and Spark itself (`spark <message>`).

**Privacy:** notifications/commands go only to *your* Telegram bot. No
analytics. Two optional 1.4 features talk elsewhere, only if you set
them up: Mac control talks to your own CybermanMac agent on your LAN,
and the Spark relay passes messages through the public ntfy.envs.net relay
under a secret topic (see 5d — read the warning there). Your bot token is stored encrypted on the phone
(AndroidKeyStore AES-GCM) and is never logged. **Treat the token like a
password** — anyone who has it controls your bot. If it ever leaks, message
@BotFather `/revoke` and get a new one.

**Security:** the app only accepts commands from your configured chat ID.
Messages from anyone else who finds your bot are ignored.

> **Upgrading from 1.0 to 1.1 — read this:** the original 1.0 signing key
> was lost, so 1.1 is signed with a new key and Android will NOT install
> it over 1.0. You must uninstall CybermanWatch 1.0 first, then install
> 1.1 and redo setup (bot token, Detect chat ID, notification access —
> including *Allow restricted settings* if the toggle is greyed out —
> battery exemption, Start bridge). Your bot itself is unchanged; the
> same token works. Future versions reuse the 1.1 key and will upgrade
> in place.
>
> **Upgrading from 1.1 to 1.2:** just install 1.2 over 1.1 — same signing
> key, no uninstall, all settings (bot token, chat ID, permissions,
> AiDot login) carry over. 1.2 is a lights-speed fix: the AiDot session
> and bulb list are cached (encrypted) so commands go straight to the
> bulb over the LAN instead of doing a cloud login + discovery wait on
> every command; bulbs are contacted in parallel with short timeouts,
> and the cache warms up in the background when the bridge starts, so
> the first command is fast too. The very first lights command after
> updating may still do one cloud fetch to build the cache (or tap
> **Find my bulbs** once to build it immediately).
>
> **Upgrading to 1.3.1:** just install it over 1.3 — same signing key,
> no uninstall, all settings carry over, and the bridge should restart
> itself after the update (1.3 added auto-restart). If it doesn't come
> back on its own (some phones restrict background starts), open
> CybermanWatch and tap Stop bridge, then Start bridge.
>
> **Upgrading to 1.3.2 (security):** just install it over 1.3.1 — same
> signing key, no uninstall, all settings carry over, and **you do NOT
> need to pair again**: your already-authorized chat stays authorized.
> 1.3.2 replaces the old "Detect chat ID" (which trusted whoever
> messaged the bot most recently) with secure one-time-code pairing for
> new setups, makes credential-save failures loud instead of silent,
> ignores stale queued commands and duplicate updates, expires old
> reply targets, and reports the bridge's real running state.
>
> **Upgrading to 2.3.1:** just install it over 2.3.0 — same signing
> key, no uninstall, settings/pairing carry over. New: **delete a
> phone camera alert** — open a phone alert in Recent alerts / View
> all and tap **Delete alert** (confirm first); its photo, video and
> thumbnail files are deleted from the phone. Command Center can do
> the same over the phone API with
> `DELETE /api/camera/alerts/<name>` (same token as the alert list).
>
> **Upgrading to 2.1.7:** just install it over 2.1.6 — same signing
> key, no uninstall, settings/pairing carry over. New: **motion
> sensitivity controls in the dashboard** — the **Security Cameras**
> card now shows **Sensitivity: Low / Medium / High** for the phone
> camera (current value highlighted, tap applies + saves
> immediately, synced with the Settings card buttons) and the same
> for the **Mac camera** via Command Center v1.8.7 (highlighted from
> Command Center, disabled when it is unreachable). New phone API
> `POST /api/camera/sensitivity` lets Command Center set the phone
> sensitivity without re-arming (invalid values are refused).
>
> **Upgrading to 2.1.4:** just install it over 2.1.3 — same signing
> key, no uninstall, settings/pairing carry over. New: **Recent
> alerts** at the bottom of the dashboard **Security Cameras**
> card (no separate card) — Mac motion snapshots from Command
> Center (LAN :8772, same Mac token), newest 6 as a thumbnail
> strip, **View all** for the full history, tap any photo to
> enlarge + Save .jpg to Downloads; phone snapshots on
> CybermanServer merge in when it answers and are silently absent
> when it doesn't. The phone API status now
> reports the real installed version (it was stuck at 2.0.0), so
> Command Center labels the build correctly.
>
> **Upgrading to 2.0.0:** just install it over 1.9.0 — same signing
> key, no uninstall, settings/pairing carry over. New: **security
> camera**. `camera arm` (rear) / `camera arm front` turns the phone
> into a motion detector: movement buzzes your watch with a snapshot
> (max 1 alert/min, 2 consecutive motion samples required, lights
> switching on/off are filtered out), and the snapshot is saved to
> CybermanServer `/files/` when reachable (the caption says honestly
> if that save failed). `camera off` disarms, `camera status`
> reports armed/facing/alerts/last motion; main menu appends
> **11 📹 Security** (nothing renumbered) and there's a **Security
> camera** card in the app with arm/disarm + sensitivity
> (low/medium/high). **Off by default, explicit arm only** — but if
> you leave it armed, it re-arms when the bridge restarts (that's
> the point of a security camera; disarm explicitly). Command
> Center v1.3 can arm/disarm it and watch **live view** over home
> Wi-Fi (`/api/camera/*` on the phone API, same token + lockout;
> live view auto-stops after ~60s without polling). New
> `POST /api/notify` lets Command Center's **Mac camera** buzz your
> watch with a snapshot. Honest limits: the camera running
> continuously drains battery and warms the phone — **keep it
> plugged in while armed**; Android shows the camera dot the whole
> time; **no audio is ever recorded**; low light = weak detection
> (no night vision); pets/curtains/TV flicker can false-positive.
> Never port-forward the phone API. Also new: **music player
> support** — `replay` restarts the current song (seek-to-start
> where the app supports it, Pandora included), `volume 50` sets
> an absolute level, and `/api/music/nowplaying` feeds Command
> Center v1.3's player (title/artist/album/progress/album art
> when the app provides it) + LRCLIB lyrics.
>
> **Upgrading to 1.9.0:** just install it over 1.8.0 — same signing
> key, no uninstall, settings/pairing carry over, no Mac agent
> change needed. New: **Command Center phone API** — a
> token-authenticated LAN HTTP server on port 8770 (default OFF;
> enable it in the new **Command Center** card, generate a token
> shown once — only its hash is stored — and paste phone IP + token
> into Command Center on your Mac) so the Mac can drive battery,
> ring, photo, lights, music, texts (send still refuses without
> explicit confirmation), clipboard/clips and Spark. LAN ONLY,
> plain HTTP + token like the CybermanMac agent: never
> port-forward 8770. Failed logins rate-limit into a 5-minute
> lockout, surfaced in the app and `status`. There is no
> shell/terminal endpoint, ever. Also new: **CybermanServer from
> your wrist** — `server status` / `server files` ask your
> jailbroken iPhone 7 dashboard (address in the new
> **CybermanServer** card, default 192.168.254.82:8000) for
> battery/health/uptime/storage and hosted files; main menu
> appends **10 🖥 Server** (nothing renumbered).
>
> **Upgrading to 1.8.0:** just install it over 1.7.1 — same signing
> key, no uninstall, settings/pairing carry over, no Mac agent
> change needed. New: **Clipboard Time Machine**. Every clip that
> passes through Cyberman — `clip <text>`, `mac clip <text>`, and
> `mac clipboard` fetches — is saved in a phone-side history
> (latest 50, encrypted at rest like your bot token). `clips`
> lists the latest 10 with time + phone/mac source; reply with a
> number to put that clip back on your phone clipboard.
> `clips <word>` searches; `clip restore <n>` restores to the
> phone, `mac clip restore <n>` to the Mac; `clips clear` wipes
> history (asks yes/no first). Honest limit: only clips Cyberman
> itself touches are recorded — Android blocks background
> clipboard reading, and a Mac copy you never fetch with
> `mac clipboard` never reaches the phone, so it isn't captured.
> History never leaves the phone except previews/entries your
> paired chat asks for.
>
> **Upgrading to 1.7.1:** just install it over 1.7.0 (or straight
> over 1.6.1, skipping 1.7.0 — it includes everything) — same signing
> key, no uninstall, settings/pairing carry over. New:
> play-by-artist from the wrist. Dictate `play Bob Dylan` and the
> phone asks Pandora to start that artist/station (via its media
> session's play-from-search if Pandora is already running, else
> the standard Android play-from-search intent targeted at
> Pandora, else your default music app). `play`, `play my music`
> and `resume` still just resume; `listen to Bob Dylan` also
> works, and `volume up` / `turn it down` now map to volume.
> Honest limit: the bot can only *ask* Pandora — whether the
> current Pandora build honors play-from-search is verified on
> the real phone, not guaranteed. If it ignores the request,
> open Pandora on the phone once and start a station there;
> pause/play/skip/volume from the wrist keep working regardless.
> The Pandora *watch* app buffering is a separate dead end (it
> wants a paired iPhone) — phone Pandora + wrist control is the
> supported path.
>
> **Upgrading to 1.7.0:** just install it over 1.6.1 — same signing
> key, no uninstall, settings/pairing/camera grant carry over. New:
> real SMS from the wrist. `texts` reads your latest messages,
> `texts <name>` shows a thread, `text <name or number> <message>`
> sends (contact lookup; if several contacts match you pick from a
> numbered list), and `text reply <message>` answers the last
> sender. **Every send asks first** — the bot shows
> "Send to Mom (…4567): 'on my way'? Reply yes / no" and only a
> `yes` within 15 minutes sends; any other command cancels.
> Numbers are only ever shown masked to the last 4 digits.
> One-time setup: Step 3 — Permissions → **Grant SMS + contacts
> access**. Because the app is sideloaded, Android may grey the
> permissions out — long-press the app icon → App info → ⋮ →
> **Allow restricted settings**, then grant. Note: sent texts go
> out as real SMS from your number, but Android only lets the
> default SMS app write them into your message history, so they
> won't appear in threads (`texts <name>` shows incoming + texts
> sent from the phone's own messaging app). Also new: clock-time
> light scheduling — `lights on at 1:00 pm`, `lights off at
> 10:30pm`, dictated `lights on at one` (a time already passed
> today schedules tomorrow and the reply says so; one timer at a
> time, replacement announced, `lights timer cancel` still works).
>
> **Upgrading to 1.6.1:** just install it over 1.6.0 — same signing
> key, no uninstall, settings/pairing/camera grant carry over. Fix:
> `photo` failed with "camera error 4" because Android 14 only grants
> while-in-use camera access to a foreground service that declares
> the **camera** type (the bridge was dataSync-only). The bridge now
> claims `dataSync|camera` once camera permission is granted
> (re-claimed on grant and before each capture, dataSync fallback if
> not granted), capture runs a dummy preview + AE precapture for
> Motorola HALs, and camera errors explain themselves.
>
> **Upgrading to 1.6.0:** just install it over 1.5.1 — same signing
> key, no uninstall, all settings and your pairing carry over. New:
> clipboard from the wrist (`mac clipboard` reads your Mac clipboard,
> `mac clip <text>` sets it, `clip <text>` sets your phone clipboard),
> phone camera (`photo` / `photo front` — grant camera access once in
> Step 3 — Permissions; the camera only fires on your explicit command
> from the paired chat), and a battery guardian (`battery` reports
> phone + Mac charge; your watch buzzes once at 20% and once at 10%
> phone battery, toggle in the Battery guardian card).
>
> **Upgrading to 1.5.1:** just install it over 1.5.0 — same signing
> key, no uninstall, all settings and your pairing carry over. Fix:
> Mac control could never connect in 1.4.0–1.5.0 ("Mac request …
> failed") because Android blocks plain-HTTP traffic by default and
> the CybermanMac agent speaks plain HTTP on your LAN; 1.5.1 permits
> cleartext for that LAN connection (Telegram, AiDot and the Spark
> relay remain HTTPS-only). No Mac re-setup needed — the address and
> token you already entered will just start working.
>
> **Upgrading to 1.5.0:** just install it over 1.4.2 — same signing
> key, no uninstall, all settings and your pairing carry over. New
> look only: dark Cyberman-inspired theme (charcoal-navy, silver,
> teal-cyan accent), header with live bridge/notification status
> pills, section cards for each setup step, and a proper app icon
> (silver head ring, teal handlebar arc + eyes). No behavior changes —
> every control works exactly as before.
>
> **Upgrading to 1.4.2:** just install it over 1.4.1 — same signing
> key, no uninstall, all settings and your pairing carry over, and
> your existing relay topic keeps working with no re-setup. Fix: the
> Spark relay now uses the public ntfy.envs.net instance instead of
> ntfy.sh, which Spark's side couldn't reach — so `spark <message>`
> replies actually come back.
>
> **Upgrading to 1.4.1:** just install it over 1.4.0 — same signing
> key, no uninstall, all settings and your pairing carry over. Fix:
> dictated commands now tolerate the punctuation/capitalization watch
> dictation inserts ("Lights, movie.", "Pause!", "Menu." all work;
> free-text messages to Spark/reply/mac say keep their punctuation).
>
> **Upgrading to 1.4.0:** just install it over 1.3.2 — same signing
> key, no uninstall, all settings and your pairing carry over. New:
> light scenes + timers, Mac control from the watch, and talk-to-Spark
> relay (each needs a one-time setup in the app, below).
>
> **1.3.1 menu fix:** Mercury on the watch does not display Telegram
> inline buttons, so the menu is now a **numbered text menu**: send
> `menu`, then reply with a number (1 = Lights, 2 = Music, 3 = Phone,
> 4 = Status, 0 = back/close). After an action the submenu is re-sent
> so you can keep replying with numbers. The tappable buttons still
> ride along and work in Telegram on your phone.

---

## Setup (in order)

### 1. Install Telegram + create your bot (on the Moto G)
1. Install **Telegram** from the Play Store and sign in (if you haven't).
2. Search for **@BotFather**, open it, send `/newbot`.
3. Pick a display name (e.g. `CybermanWatch`) and a username ending in
   `bot` (e.g. `joseph_cyberman_bot`).
4. BotFather replies with a **token** like `123456789:AAE...`. Copy it.
   Keep it private.
5. Open your new bot (tap its username) so the chat exists. You'll send
   it a pairing code in step 3 — don't send anything yet.

### 2. Install CybermanWatch on the Moto G
1. Download `cybermanwatch.apk` to the phone.
2. Tap it. Android will warn about installing from this source — allow
   "Install unknown apps" for your browser/Files app when prompted, then
   install. (This is normal for sideloaded apps; it's not from the Play Store.)
3. Open **CybermanWatch**.

### 3. Configure the app
1. Paste the bot token into the token field.
2. Tap **Pair my chat**. The app shows a one-time 8-character code.
   Send that exact code to your bot in Telegram within 5 minutes.
   Only the chat that sends the code gets paired — a stranger messaging
   your bot can't take it over. The code is single-use; wrong guesses
   are limited, and **Cancel pairing** invalidates it immediately.
3. Tap **Send test message**. You should get a Telegram message from your bot.
4. Tap **Grant notification access** → find **CybermanWatch** → allow.
   Without this, no notifications are forwarded and music control is limited.
5. Tap **Disable battery optimization for this app** → allow. Without this,
   Android may kill the bridge in the background.
6. Optional: **Grant Do Not Disturb access** if you want the `dnd` command.
7. Tap **Start bridge**. A persistent "CybermanWatch" notification appears —
   that's the foreground service keeping the connection alive. Leave it.
8. Optional: scroll to the per-app filter and uncheck any apps you don't
   want buzzing your wrist. (Telegram itself is always skipped so messages
   don't loop.)

### 4. Set up the watch
1. On the Apple Watch, open the **App Store** and install **Mercury**
   (free Telegram client; sending and receiving both work).
2. Open Mercury and sign in with your Telegram account (QR code or
   phone number, follow its on-screen login).
3. Make sure the watch is on Wi-Fi (your Series 4 is GPS-only, so it needs
   Wi-Fi to receive). Away from home Wi-Fi, turn on your Moto G's **mobile
   hotspot** and connect the watch to it.
4. Send yourself a test: have someone text you, or tap **Send test message**
   in CybermanWatch. It should buzz your wrist via Mercury.

### 5. Commands (message your bot from Telegram / Mercury)
- `pause`, `play`, `toggle`, `skip`, `back` — music control
  (`pause my music` works too — extra words are ignored)
- `play Bob Dylan` — play-by-artist: asks Pandora (or your default
  music app) on the phone to start that artist; `play` alone and
  `play my music` just resume
- `vol+`, `vol-`, `volume up`, `turn it down` — volume
- `menu` — numbered text menu (aliases: `gui`, `buttons`, `panel`).
  Mercury on the watch doesn't show Telegram inline buttons, so reply
  with a number: 1 Lights, 2 Music, 3 Phone, 4 Status, 5 Mac, 6 Spark,
  7 Photo, 8 Battery,
  0 back/close.
  Submenus work the same way (e.g. Lights: 1 on, 2 off, 11 status,
  0 back) and are re-sent after each action. A menu stays active for
  15 minutes; a number with no menu open just prompts you to send
  `menu`. `lights`, `music`, `phone`, `mac` jump straight to that submenu,
  and `back` goes back while a menu is open. In Telegram on your
  phone the same menus also have tappable buttons.
- `controls` — opens the Music menu directly
- `reply <text>` — replies to the most recent message notification
- `dismiss` — clears phone notifications
- `ring` / `stop` — find your phone (max-volume alarm for 15s)
- `flashlight on/off`
- `dnd on/off` — Do Not Disturb (needs the optional permission)
- `status`, `help`
- `lights on` / `lights off` — AiDot bulbs (see below)
- `lights 50` — brightness percent (`lights 0` = off)
- `lights red` — color (red/green/blue/purple/pink/orange/yellow/cyan/
  teal/magenta/white, or hex like `lights #00ff00`)
- `lights warm` / `lights cool` / `lights 3000k` — white temperature
- `lights status` — report each bulb's state (plus pending timer/scene)
- `lights movie` — scene: 15% warm 2700K
- `lights night` — scene: 5% warm 2200K
- `lights focus` (alias `bright`) — scene: 100% cool 5000K
- `lights sunrise` — scene: fade 5%→100%, 2200K→4000K over 10 minutes
- `lights party` — scene: color cycle for 2 minutes, ends warm white
  (any other lights command cancels a running scene)
- `lights off in 30` / `lights on in 15` — timer (minutes; `30m`,
  `1h`, `1h30m` also work; 1 min–12 h). One timer at a time; a new one
  replaces the old. `lights timer cancel` cancels. The deadline is
  saved, so it survives a bridge restart (fires at once if overdue).
- `lights on at 1:00 pm` / `lights off at 10:30pm` / `lights on at
  one` — clock-time timer. A time already passed today rolls to
  tomorrow and the reply confirms the exact date/time. Same single
  timer slot as the relative timer (replacement is announced).
- `mac status` / `mac lock` / `mac sleep` / `mac wake` /
  `mac screenshot` (photo lands in the bot chat) / `mac say <text>` /
  `mac open <app name or url>` — CybermanMac agent (see 5c).
  No terminal/shell command, deliberately.
- `spark <message>` (alias `ask spark <message>`) — ask Spark from
  your wrist; the reply buzzes here, can take a minute (see 5d).
- `mac clipboard` — read your Mac clipboard to your watch (truncated
  at 3500 chars); `mac clip <text>` — set your Mac clipboard.
- `clip <text>` — put text on your phone clipboard.
- `clips` — Clipboard Time Machine: latest 10 saved clips (time,
  phone/mac source, preview). Reply with a number within
  15 minutes to restore that clip to your phone clipboard.
  `clips <word>` searches history (numbers stay the same).
  `clip restore <n>` / `mac clip restore <n>` restore entry n to
  the phone / Mac clipboard. `clips clear` wipes history after a
  yes/no confirm. Only clips passing through Cyberman are saved
  (see the 1.8.0 upgrade note) — latest 50, encrypted on the
  phone. Follow-up priority: a pending text confirmation beats a
  clips number, which beats the numbered menu.
- `photo` / `photo front` — snap the phone camera, photo lands in the
  bot chat. Needs the one-time camera grant in Step 3 — Permissions;
  only ever fires on this command from your paired chat.
- `battery` — phone battery % (+charging) and Mac battery if Mac
  control is set up. Battery guardian alerts (20%/10%, once per
  discharge) can be toggled in the app.
- `texts` — latest 5 SMS (sender, time, body). `texts <name>` —
  recent thread with that contact.
- `text <name or number> <message>` — send a real SMS, e.g.
  `text Mom on my way`. Ambiguous names get a numbered choice.
  Always confirmed first: reply `yes` to send, `no` to cancel
  (15-minute expiry; any other command cancels). Long messages
  send as multipart; the bot reports sent/failed honestly.
- `text reply <message>` — answer the most recent SMS sender
  (same yes/no confirmation). Plain `reply <message>` still
  replies to the last notification, unchanged.
  Needs the one-time SMS + contacts grant in Step 3 (sideloaded
  apps may need *Allow restricted settings* first).
- `server status` (or just `server`) — CybermanServer battery/
  health/cycles, uptime, storage, load. `server files` — files
  hosted on it. Dictation works ("Server, status."). Needs the
  server running v3 (server-v3.py) on the same Wi-Fi; address is
  set in the CybermanServer card.

### 5b. AiDot lights (optional, new in 1.1)
Controls AiDot Wi-Fi bulbs (e.g. Wi-Fi RGBW A19 2nd Gen) directly over
your home Wi-Fi — no AiDot cloud commands, no extra hub. How it works:
the app signs in to AiDot's cloud only to fetch your bulb list and each
bulb's local key (same approach as Home Assistant's official AiDot
integration), caches that encrypted on the phone, and then talks to the
bulb itself on your LAN. The cache refreshes in the background about
once a day; changing your AiDot email/password clears it.

1. Make sure the bulb is set up in the AiDot app and your **phone is on
   the same home Wi-Fi** as the bulb.
2. In CybermanWatch, scroll to **AiDot lights**, enter the **same email
   + password as the AiDot app**, tap **Save AiDot login**. (Stored
   encrypted on the phone, sent only to AiDot over HTTPS, never logged.
   Nobody else needs it — don't send it to anyone.)
3. Tap **Find my bulbs**. It should list your bulb(s) by name. If it says
   wrong email/password, re-check them against the AiDot app.
4. Optional bulb selection: leave all unchecked to control **every bulb
   that's reachable** — offline/unplugged bulbs are skipped and reported,
   they don't break the command. Check specific bulbs to control only
   those.
5. Tap **Test: lights on** / **Test: lights off** in the app, or send
   `lights on` to your bot from Mercury on the watch. The reply tells
   you per bulb what happened.

### 5c. Mac control (optional, new in 1.4)
Controls your Mac from your watch through the CybermanMac agent
(token-gated, LAN only, default port 8765). Setup:
1. Start the CybermanMac agent on your Mac. It prints the **Mac IP**,
   **port**, and **pairing token** (and, on TLS-capable agents, a
   **TLS fingerprint**).
2. In CybermanWatch, scroll to **Mac control**, enter those, tap
   **Save Mac settings**, then **Test Mac connection**.
   **Mac agent TLS fingerprint (v2.4.2):** paste the agent's
   fingerprint into that field and Mac status / lock / screenshot /
   say / open (phone + wrist) use **pinned HTTPS only** — SHA-256
   certificate pin, no plain-HTTP fallback ever; a wrong/rotated
   certificate fails before the token is sent. Leave it **blank**
   only for an agent without TLS yet: that keeps legacy plain HTTP
   working, and Settings warns that the token/commands are then
   unencrypted on your LAN. This fingerprint is **different** from
   the Command Center (Mac camera, :8772) fingerprint field below
   it — paste each where it belongs. The pairing token itself is
   unchanged either way.
3. From the watch: `mac status`, `mac lock`, `mac sleep`, `mac wake`,
   `mac screenshot`, `mac say <text>`, `mac open Safari` (or a URL) —
   or menu → 5 Mac.
Phone and Mac must be on the same Wi-Fi (or Tailscale). **LAN only —
never port-forward the agent.** The pairing token is stored encrypted
on the phone. Lock/screenshot may need Accessibility / Screen
Recording permission for the agent on the Mac; the bot reply surfaces
the agent's error honestly if so. If your agent is a newer version
than the API this was built against, unknown endpoints report a clear
404-style error instead of fake success.

### 5d. Talk to Spark (optional, new in 1.4)
Send `spark <message>` to your bot from Mercury; Spark's reply comes
back as a bot message and buzzes your wrist. How it works: the app
posts your message to a secret topic on **ntfy.envs.net** (a free public
relay), Spark polls it, answers, and posts the reply back; the bridge
polls for replies every ~15s while running.
Setup:
1. In CybermanWatch, scroll to **Talk to Spark**, tap
   **Create / show relay topic**, then **Copy relay topic**.
2. Give that exact topic to Spark in chat, once. Spark sets up its
   side; after that `spark <message>` just works.
**Security, honestly:** ntfy.envs.net is a public server and messages are
not end-to-end encrypted. The random topic name is the only secret —
anyone who learns it can read your Spark messages and post fake
replies. Treat it like a password, never send passwords/secrets
through `spark`, and tap **Regenerate relay topic** if it leaks
(then give Spark the new topic; the old one stops working).

### 5e. Command Center phone API (optional, new in 1.9)
Lets Cyberman Command Center on your Mac control this phone.
1. In CybermanWatch, scroll to **Command Center**, tick
   **Enable phone API on port 8770**, tap **Generate token**.
   The token is shown **once** (only its SHA-256 hash is stored);
   copy it immediately. Generating again revokes the old token.
2. In Command Center on your Mac → Settings, paste the **phone IP**
   shown in the card + the token → Save.
3. The API only runs while the bridge runs. Phone and Mac must be
   on the same Wi-Fi. **LAN only — never port-forward port 8770.**
   Plain HTTP + Bearer token, same trust model as the CybermanMac
   agent; 10 failed logins in a minute lock it for 5 minutes.
   Texting from the Mac still requires the confirm dialog there,
   and the phone independently refuses any send without
   `confirmed:true`. No shell endpoint exists.

### 5f. CybermanServer (optional, new in 1.9)
Your jailbroken iPhone 7 dashboard (server-v3.py) from the wrist:
`server status`, `server files`, or menu → 10 Server. Set its IP
in the **CybermanServer** card if it changes (default
192.168.254.82:8000) and tap **Test CybermanServer**. LAN only —
never port-forward the server either.

### 6. Cancel the Merge trial
Once CybermanWatch is buzzing your wrist reliably for a day or two, cancel
Merge before the trial ends so you don't get charged: check where you
subscribed (Google Play → profile → Payments & subscriptions, or the Apple
App Store → your account → Subscriptions) and cancel there. Keep Merge
installed until you've confirmed the bridge works — then you can delete it.

---

## Troubleshooting
- **No notifications on watch:** Is the bridge started (persistent
  notification visible)? Notification access granted? Watch on Wi-Fi (or
  phone hotspot)? Is the app checked in the per-app filter? Note ongoing/
  silent notifications and duplicates within 60s are skipped on purpose.
- **Commands ignored:** Wrong chat ID is the usual cause — the app only
  obeys your paired chat. Re-pair in Step 2. Also confirm the bridge is
  started and the phone has internet.
- **Test message fails:** Token pasted wrong (extra spaces), bot never
  messaged (step 1.5), or no internet on the phone.
- **Music commands do nothing:** Notification access must be granted for
  full media control. Start music in your player app first, then try
  `toggle`. Some players ignore media keys.
- **Reply fails:** The notification expired or the app doesn't support
  notification replies. Wait for a fresh message notification and retry.
  `reply` always targets the *most recent* replyable notification.
- **Bridge stops after a while:** Battery optimization is killing it —
  redo step 3.5. Some manufacturers (Xiaomi, Samsung, Huawei, Oppo,
  Vivo) add extra background restrictions beyond stock Android: also
  allow CybermanWatch to autostart / run in the background in the
  phone's battery or app-management settings, and don't swipe it away
  from Recents if your phone kills swiped apps. If the app says
  "enabled but not running", tap Stop bridge, then Start bridge. Also check Moto battery settings for "restricted" apps.
- **Double buzz (phone + watch):** Expected — Android still alerts on the
  phone. Use vibrate-only / Do Not Disturb on the phone while wearing the watch.
- **Delay:** A few seconds is normal (phone → Telegram → watch over Wi-Fi).
  This is not Bluetooth-direct like Merge. Lights commands should land
  within a few seconds; if one is slow, sending it again just queues a
  second command behind the first — wait for the bot's reply instead.
- **Lights don't respond:** Phone and bulb must be on the same Wi-Fi
  (not mobile data, not a guest network with client isolation). Bulb
  must have power at the wall switch. Tap **Find my bulbs** — if that
  fails, it's the login/cloud; if it lists bulbs but commands say
  unreachable, it's the local network. Note: controlling the bulb from
  CybermanWatch may briefly kick the AiDot app's own local connection
  (the bulb accepts one local login at a time); the AiDot app reconnects
  on its own.

## Known limitations
- Notifications only arrive when the watch has internet (Wi-Fi/hotspot).
- No health/activity sync, no native watch alerts (they arrive as Telegram
  messages), no phone calls from the watch.
- Debug-signed APK (fine for personal sideloading; not Play Store).
- Spark relay replies only arrive while the bridge is running, and
  take seconds-to-a-minute (relay polling, not instant chat).
- A running scene (sunrise/party) stops if the bridge restarts; the
  lights timer survives restart (deadline is persisted).
- Mac control needs the CybermanMac agent running and reachable on
  the LAN/Tailscale; a sleeping Mac can't answer until it wakes.

## Source
Kotlin, single module, minSdk 26 / targetSdk 34, package
`com.joseph.cybermanwatch`. Gradle project included for Android Studio;
`build-manual.sh` builds the APK with kotlinc + aapt2/d8/apksigner.
Unit tests cover command parsing, dedupe, formatting, the AiDot
protocol (framing, AES, login/action JSON, discovery, bulb parsing,
cache codec, parallel bulb runner), the menu callback mapping,
numbered text-menu rendering and number resolution, secure pairing
(correct/wrong/expired/reused/competing/cancelled/restart), secret-box
encryption failure modes, poll policy (duplicate/stale/backoff/
authorization), light scenes/timer parsing and scene-runner
cancellation, Mac command parsing/response/error mapping against a
fake agent, and Spark relay topic/codec/dedupe/client against a fake
relay, dictation-punctuation tolerance, and the cleartext-manifest
regression guard for Mac control, and v1.6 clipboard/photo/battery
parsing, battery-alert decisions, and menu appends, and v1.7
SMS parsing, contact matching, and the confirmation state
machine, and v1.7 clock-time light scheduling incl.
passed-time rollover, v1.7.1 play-by-artist parsing
(play query vs filler/resume, volume phrases), and v1.8
clipboard-history logic (cap/dedupe/search/restore parsing,
pick/clear session, SMS-vs-clips-vs-menu follow-up priority),
v1.9 phone-API auth/hash/lockout/routing/confirmed-send refusal/
lights+music mapping, and CybermanServer command parsing +
status/files JSON formatting, and v2.0 security-camera
motion diff (synthetic frames incl. global-brightness rejection),
alert gate cooldown, camera command parsing/routing, menu
append, camera/notify API routing + notify validation/limiting,
CybermanServer upload-name parsing, now-playing
position/art logic, and replay/volume parsing
— 242 tests.
Version 2.0.0
(versionCode 18), signed with the preserved key at
`build/debug.keystore` so it upgrades in place over 1.1+ — do not
delete that keystore.
