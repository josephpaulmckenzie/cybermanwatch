# CybermanWatch

Forwards your Moto G notifications to your own private Telegram bot — read
them on your Apple Watch (Series 4) with the Mercury app — and lets you
control your phone by messaging the bot: music pause/play/skip, volume,
reply to the last message, ring/find phone, flashlight, Do Not Disturb,
dismiss notifications, and your AiDot light bulbs.

**Privacy:** everything goes only to *your* Telegram bot. No analytics, no
third-party servers. Your bot token is stored encrypted on the phone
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
- `vol+`, `vol-` — volume
- `menu` — numbered text menu (aliases: `gui`, `buttons`, `panel`).
  Mercury on the watch doesn't show Telegram inline buttons, so reply
  with a number: 1 Lights, 2 Music, 3 Phone, 4 Status, 0 back/close.
  Submenus work the same way (e.g. Lights: 1 on, 2 off, 11 status,
  0 back) and are re-sent after each action. A menu stays active for
  15 minutes; a number with no menu open just prompts you to send
  `menu`. `lights`, `music`, `phone` jump straight to that submenu,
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
- `lights status` — report each bulb's state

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

## Source
Kotlin, single module, minSdk 26 / targetSdk 34, package
`com.joseph.cybermanwatch`. Gradle project included for Android Studio;
`build-manual.sh` builds the APK with kotlinc + aapt2/d8/apksigner.
Unit tests cover command parsing, dedupe, formatting, the AiDot
protocol (framing, AES, login/action JSON, discovery, bulb parsing,
cache codec, parallel bulb runner), the menu callback mapping,
numbered text-menu rendering and number resolution, secure pairing
(correct/wrong/expired/reused/competing/cancelled/restart), secret-box
encryption failure modes, and poll policy (duplicate/stale/backoff/
authorization) — 52 tests.
Version 1.3.2
(versionCode 6), signed with the preserved key at
`build/debug.keystore` so it upgrades in place over 1.1+ — do not
delete that keystore.
