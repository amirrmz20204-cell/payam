# پیام (Payam)

**پیام** یک پیام‌رسان اندروید بدون سرور مرکزی است: نه شماره تلفن، نه ایمیل، نه حساب گوگل، نه Firebase و نه سرور واسط. پیام‌ها با رمزنگاری سرتاسری Signal محافظت می‌شوند و از دو مسیر جابه‌جا می‌شوند: **مش محلی** (بلوتوث BLE و وای‌فای محلی، بدون اینترنت) و **نوستر** (پاکت‌های NIP-17 روی رله‌های عمومی، به‌طور پیش‌فرض از راه تور/اوربات).

**Payam** is a serverless Android messenger: no phone number, no e-mail, no Google account, no Firebase, no central server. Messages use Signal end-to-end encryption and travel over two paths: a **local mesh** (Bluetooth LE and local Wi-Fi, no internet needed) and **Nostr** (NIP-17 gift-wrapped envelopes on public relays, through Tor/Orbot by default).

- بستهٔ برنامه: `com.payam.mesh`
- مجوز: GPLv3 (فایل [`LICENSE`](LICENSE))
- مدل تهدید: [`THREAT_MODEL.md`](THREAT_MODEL.md) (انگلیسی و فارسی)
- حداقل اندروید: 7.0 (API 24)، هدف: Android 14 (API 34)، کامپایل: API 36

---

## English

### What it does

- **Identity, no account.** On first launch the app generates an Ed25519 signing key, an X25519 prekey, a libsignal identity + signed prekey + Kyber-1024 prekey, and a Nostr key. Nothing leaves the device unless you share your card. The display name is a random Persian name plus a 4-digit tag (e.g. `آرام·4821`).
- **Contact cards.** `payam://card/<base64>` carries your public keys and is signed with your Ed25519 key. Share it by QR code or copy/paste. `payam://join/<base64>` is a group/channel invite with an admin signature and the group key material, sealed end-to-end to the invitee's card.
- **Signal protocol.** Every conversation uses libsignal (`org.signal:libsignal-android`). Prekey bundles are exchanged through contact cards; messages are encrypted with the Double Ratchet. Groups and channels use libsignal **sender keys**; the sender key is distributed pairwise and rotated on creation, membership change and admin change.
- **Two transports, one e2e layer above both.**
  - **BLE mesh**: GATT server + client, advertising and scanning, Noise XX handshake (Noise_XX_25519_ChaChaPoly_SHA256), 37-byte routable packet header, per-day destination tags (no stable identifiers on the air), TTL 7, flood relay with dedupe, fragmentation up to 64 KiB, store-and-forward in RAM. GATT service `bbfbe4da-bad5-4b6d-986a-3d77a5519a62`.
  - **Local Wi-Fi fallback**: UDP beacon on port 47732 (13-byte format `0xFF 'P' 0x01 | nodeTag(8) | tcpPort(2)`) and TCP links with the `0xFF 'P' 'R' '1'` marker, both protected by the same Noise XX handshake.
  - **Nostr**: NIP-17 private direct messages and gift-wrapped group messages. Kind 1059 wrap signed with a throwaway key, kind 13 seal signed by the sender with a fuzzed timestamp, kind 14 rumor unsigned. Content is NIP-44 v2 encrypted. Extra `t` tag `mlmchat/nostr-tag/1`. The wire format carries no sender id: direct messages use `{"v":1,"t":"sig","mt":2|3,"b":...}`, group messages `{"v":1,"t":"grp","gid":...,"b":...}`; control records (`hello`, `ack`, `skdm`, `group_info`, `join`) travel inside the Signal plaintext.
- **Transport routing.** `AUTO` (mesh first, then Nostr), `BLE` (mesh only), `NOSTR` (internet only). If a path fails the encrypted payload goes to an outbox table and is retried by a WorkManager job for up to 7 days; messages never fall back to plaintext.
- **Tor by default.** Nostr connects only through Orbot's local SOCKS proxy `127.0.0.1:9050`. If Tor is on and Orbot is not reachable, the Nostr path stays off silently — there is no clearnet leak; messages wait in the outbox or go over the mesh. Turning Tor off is possible in Settings, with an explicit warning.
- **Encrypted storage.** SQLCipher database (Room), key derived from a 32-byte master secret wrapped by an Android Keystore AES-GCM key; sealed records use Argon2id + AES-GCM. Attachments are AES-GCM encrypted per file before being written; the file key is sealed in the Keystore-backed store. Settings and relay list hold no secrets.
- **RAM-only mode.** Switching it on deletes the on-disk database and history immediately and keeps new messages only in an in-memory SQLite database; closing the app discards them.
- **Self-destruct.** Optional per-message timer (30 s to 1 day) deletes expired messages on both sides; expired files are removed.
- **Panic wipe.** Triple-tap the title «پیام» on the home screen, or use the confirmed button in Settings. The app stops the mesh service and Nostr sockets, cancels workers, zeroises keys in memory, deletes the SQLCipher database and its WAL/SHM files, encrypted attachments, cache, sealed Keystore records, the Keystore key and all settings, then shows an “identity erased” screen with a button to create a new identity.
- **Safety numbers.** Each chat has a Signal safety number screen; a changed identity key raises a warning.
- **Persian RTL UI.** Jetpack Compose Material 3, right-to-left from the first pixel, Telegram-like chat list and bubbles, photo/file/voice attachments (voice notes recorded with `MediaRecorder`).

### Limits you should know

- **Offline vs. 4G.** BLE works without any internet or SIM. Reaching someone far away needs the Nostr path, which needs internet and Orbot. Nostr relays are public infrastructure: they see ciphertext envelopes, timing and sizes, and they can drop or delay messages.
- **Attachments are capped at 40 KiB** because they travel inside the e2e Signal message. Larger files are rejected with a message.
- **Notifications** appear only while the foreground service is running (Android shows its persistent notification). The app is not a push-notification client.
- **Background limits.** Android may stop the mesh service under battery optimisation; the app then resumes it the next time you open it.
- **Orbot, not embedded Tor.** The app uses the Orbot app's SOCKS proxy instead of shipping an embedded Tor binary. This keeps the APK small and avoids bundling native Tor; the trade-off is that the user must install Orbot once.
- **No metadata anonymity on the mesh.** One-hop peers on the mesh see the day tag and traffic volume; the destination tag rotates daily. Flood routing means nearby nodes relay encrypted packets.
- This is an early implementation. It has not been audited and no field deployment has been tested yet (see “What needs a real phone” below).

### Libraries (all resolved from Maven Central / Google Maven)

| Purpose | Library |
|---|---|
| Signal protocol | `org.signal:libsignal-android:0.86.5` |
| Noise XX handshake | `org.signal.forks:noise-java:0.1.1` |
| secp256k1 / Schnorr (Nostr) | `fr.acinq.secp256k1:secp256k1-kmp-jni-android:0.21.0` |
| Symmetric crypto, Argon2id, ChaCha20 | `org.bouncycastle:bcprov-jdk18on:1.80` |
| Encrypted database | `net.zetetic:sqlcipher-android:4.6.1`, Room 2.7.1 |
| SQLite KTX | `androidx.sqlite:sqlite-ktx:2.5.0` |
| Background retry | `androidx.work:work-runtime-ktx:2.10.1` |
| WebSocket to relays | `com.squareup.okhttp3:okhttp:4.12.0` |
| QR codes | `com.google.zxing:core:3.5.3` |
| UI | Jetpack Compose BOM 2025.05.01, Material 3, navigation-compose 2.9.0 |
| Kotlin / Gradle | Kotlin 2.2.0, KSP 2.2.0-2.0.2, AGP 8.11.1, Gradle 8.14.3 |

No Firebase, FCM, Google Play services, Google Nearby, analytics or crash reporting library is used.

The BLE GATT UUIDs, beacon format and the narrow relay/outbox design were written after studying the protocol description of the mlmvpn project; no code was copied. Based on the mlmvpn project (github.com/mlmvpn/mlmvpn_android) for its protocol design ideas (BLE service layout, local beacon framing, Nostr gift-wrap tag scheme).

### Build

Requirements: JDK 17, Android SDK platform 36 + build-tools 36.0.0, `ANDROID_HOME` set (or `local.properties` with `sdk.dir`).

```bash
./gradlew assembleDebug
# output: app/build/outputs/apk/debug/app-debug.apk
```

### Project layout (short)

```
app/src/main/java/com/payam/mesh/
  PayamApp.kt, AppContainer.kt
  crypto/      CryptoBox, Vault (SecureStore), Identity, Secp256k1Ops, SignalSessionManager
  model/       ContactCard, PreKeyMaterial, InviteLink
  transport/   TransportRouter
    mesh/      MeshPacket, NoiseLink, MeshRouter, BleMeshTransport, LocalLinkTransport, MeshForegroundService
    nostr/     NostrEvent, Nip44, Nip17, TorGate, NostrRelayClient, NostrTransport
  data/        Entities, Daos, PayamDatabase, SettingsStore, MessageRepository
  service/     OutboxWorker
  ui/          MainActivity, MainViewModel, ChatViewModel, ChatListScreen, ChatScreen,
               SettingsScreens, Qr, theme/Theme
```

### What needs a real phone to test

The following cannot be verified in a build-only environment:

1. **BLE mesh**: advertising, scanning, GATT connect on two phones, Noise XX handshake, MTU negotiation and chunked writes, relay across a third phone.
2. **Local Wi-Fi beacon/link**: UDP 47732 multicast on a real LAN, TCP link and marker, Noise handshake.
3. **Signal sessions live between two devices**: prekey bundle from a scanned QR card, first message, ratchet, identity-change warning, group sender key distribution (`skdm`) and rotation.
4. **SQLCipher + Android Keystore** on device (key generation, sealed store, database open after restart), and SQLCipher native library load.
5. **Orbot SOCKS path** to real public relays (`wss://` over 127.0.0.1:9050), NIP-17 publish and unwrap through a real relay, Tor-off and Orbot-down behaviour.
6. **Media**: photo/file picker, 40 KiB limit, voice recording and playback, permission prompts.
7. **Panic wipe** end to end: triple-tap, service stop, files and Keystore alias removed, fresh identity afterwards.
8. **Notification permission and foreground service** behaviour on Android 12+ and battery optimisation.
9. **QR share/scan**: showing the card QR on one phone and adding it on another, deep link `payam://` from another app.
10. **Self-destruct timers** across two devices and outbox retries in real network loss.

---

## فارسی

### این برنامه چه می‌کند

- **هویت بدون حساب کاربری.** در نخستین اجرا برنامه یک کلید امضای Ed25519، یک پیش‌کلید X25519، هویت و پیش‌کلیدهای libsignal (شامل Kyber-1024) و کلید نوستر می‌سازد. هیچ چیزی از دستگاه بیرون نمی‌رود مگر آنکه خودتان کارت‌تان را به اشتراک بگذارید. نام نمایشی یک نام تصادفی فارسی به‌همراه یک برچسب چهاررقمی است (مثلاً «آرام·4821»).
- **کارت مخاطب.** نشانی `payam://card/<base64>` کلیدهای عمومی شما را دارد و با کلید Ed25519 امضا شده است. آن را با QR یا رونوشت/چسباندن به اشتراک بگذارید. نشانی `payam://join/<base64>` دعوت‌نامهٔ گروه یا کانال است با امضای مدیر و کلیدهای گروه که سرتاسری برای کارت دعوت‌شده رمز می‌شود.
- **پروتکل Signal.** همهٔ گفت‌گوها از libsignal استفاده می‌کنند. بستهٔ پیش‌کلید از راه کارت مخاطب رد و بدل می‌شود و پیام‌ها با Double Ratchet رمز می‌شوند. گروه‌ها و کانال‌ها از **کلید فرستنده** (sender key) لیب‌سیگنال استفاده می‌کنند؛ کلید فرستنده به‌صورت دودویی پخش می‌شود و با ساخت گروه، تغییر اعضا و تغییر مدیر چرخش می‌کند.
- **دو مسیر، یک لایهٔ رمزنگاری سرتاسری.**
  - **مش بلوتوث:** سرور و کلاینت GATT، تبلیغ و پویش، دست‌دادن Noise XX، سرآیند مسیریابی ۳۷ بایتی، برچسب مقصد روزانه (هیچ شناسهٔ ثابتی روی هوا نیست)، TTL هفت، سیل با حذف تکراری، قطعه‌قطعه تا ۶۴ کیلوبایت و ذخیره و ارسال در RAM. سرویس GATT با شناسهٔ `bbfbe4da-bad5-4b6d-986a-3d77a5519a62`.
  - **وای‌فای محلی:** چراغ UDP روی درگاه ۴۷۷۳۲ (قالب ۱۳ بایتی `0xFF 'P' 0x01 | nodeTag(8) | tcpPort(2)`) و پیوند TCP با نشانگر `0xFF 'P' 'R' '1'`؛ هر دو با همان دست‌دادن Noise XX محافظت می‌شوند.
  - **نوستر:** پیام‌های خصوصی NIP-17 و پیام‌های گروهی بسته‌بندی‌شده (gift wrap). رویداد نوع ۱۰۵۹ با کلید یکبارمصرف امضا می‌شود، مهر نوع ۱۳ با کلید فرستنده و زمان تصادفی‌شده، و شایعهٔ نوع ۱۴ بدون امضا است. محتوا با NIP-44 نسخهٔ ۲ رمز می‌شود. برچسب اضافهٔ `t` با مقدار `mlmchat/nostr-tag/1`. قالب روی سیم شناسهٔ فرستنده ندارد: پیام مستقیم `{"v":1,"t":"sig","mt":2|3,"b":...}` و پیام گروهی `{"v":1,"t":"grp","gid":...,"b":...}`؛ کنترل‌ها (`hello`، `ack`، `skdm`، `group_info`، `join`) داخل متن رمزشدهٔ Signal می‌روند.
- **مسیریابی.** «خودکار» (اول مش، بعد نوستر)، «بلوتوث» (فقط مش) و «نوستر» (فقط اینترنت). اگر مسیر شکست بخورد، محمولهٔ رمزشده به صف خروج (outbox) می‌رود و کارگر WorkManager تا ۷ روز دوباره تلاش می‌کند؛ هیچ‌وقت متن ساده جایگزین نمی‌شود.
- **تور به‌طور پیش‌فرض.** نوستر فقط از راه درگاه SOCKS محلی اوربات `127.0.0.1:9050` وصل می‌شود. اگر تور روشن باشد و اوربات در دسترس نباشد، مسیر نوستر بی‌صدا خاموش می‌ماند — هیچ نشت مستقیمی رخ نمی‌دهد؛ پیام‌ها در صف می‌مانند یا از مش می‌روند. خاموش کردن تور در تنظیمات ممکن است، با هشدار روشن.
- **ذخیره‌سازی رمزشده.** پایگاه دادهٔ SQLCipher با Room؛ کلید از یک راز اصلی ۳۲ بایتی مشتق می‌شود که با کلید AES-GCM در Android Keystore پیچیده شده است. رکوردهای مهرشده با Argon2id و AES-GCM محافظت می‌شوند. پیوست‌ها پیش از نوشتن روی دیسک با AES-GCM رمز می‌شوند و کلید فایل در همان مخزن امن مهر می‌شود. تنظیمات و فهرست رله‌ها راز ندارند.
- **حالت فقط RAM.** با روشن کردن آن، پایگاه دادهٔ روی دیسک و تاریخچه بی‌درنگ پاک می‌شود و پیام‌های تازه فقط در پایگاه دادهٔ درون‌حافظه‌ای می‌مانند؛ بستن برنامه آن‌ها را از بین می‌برد.
- **نابودی خودکار.** زمان‌سنج اختیاری برای هر پیام (۳۰ ثانیه تا ۱ روز) که پیام منقضی را از هر دو طرف پاک می‌کند و فایل‌های منقضی را حذف می‌کند.
- **پاک‌سازی فوری.** سه بار ضربهٔ سریع روی عنوان «پیام» در صفحهٔ اصلی، یا دکمهٔ تأییدشده در تنظیمات. برنامه سرویس مش و سوکت‌های نوستر را متوقف می‌کند، کارگرها را لغو می‌کند، کلیدها را در حافظه صفر می‌کند، پایگاه دادهٔ SQLCipher با فایل‌های WAL/SHM، پیوست‌های رمز، کش، رکوردهای مهرشدهٔ Keystore، خود کلید Keystore و تنظیمات را حذف می‌کند و سپس صفحهٔ «هویت پاک شد» با دکمهٔ ساخت هویت تازه را نشان می‌دهد.
- **شمارهٔ امنیتی.** هر گفت‌گو صفحهٔ شمارهٔ امنیتی Signal دارد؛ تغییر کلید هویت هشدار می‌دهد.
- **رابط فارسی راست‌به‌چپ.** Jetpack Compose Material 3، راست‌به‌چپ از نخستین نقطه، فهرست گفت‌گو و حباب‌های شبیه تلگرام، پیوست عکس/فایل/صدا (ضبط با `MediaRecorder`).

### محدودیت‌هایی که باید بدانید

- **آفلاین در برابر 4G.** بلوتوث بدون اینترنت و سیم‌کارت کار می‌کند. رسیدن به فرد دور نیاز به مسیر نوستر دارد که به اینترنت و اوربات نیاز دارد. رله‌های نوستر زیرساخت عمومی‌اند: پاکت‌های رمزشده، زمان و اندازه را می‌بینند و می‌توانند پیام را نگه دارند یا دیر برسانند.
- **پیوست حداکثر ۴۰ کیلوبایت** است، چون داخل پیام سرتاسری Signal می‌رود. فایل بزرگ‌تر با پیام خطا رد می‌شود.
- **اعلان‌ها** فقط تا وقتی سرویس پیش‌زمینه روشن است نمایش داده می‌شوند. برنامه کلاینت اعلان‌های فشاری (push) نیست.
- **محدودیت پس‌زمینه.** اندروید ممکن است سرویس مش را به‌خاطر بهینه‌سازی باتری متوقف کند؛ برنامه در باز شدن بعدی آن را دوباره راه می‌اندازد.
- **اوربات، نه تور توکار.** برنامه از درگاه SOCKS برنامهٔ اوربات استفاده می‌کند، نه از فایل اجرایی تور درون خود. این کار حجم برنامه را کم می‌کند؛ در عوض کاربر باید یک بار اوربات را نصب کند.
- **روی مش، ناشناسی کامل نیست.** همسایهٔ یک‌پله‌ای برچسب روز و حجم ترافیک را می‌بیند؛ برچسب مقصد روزانه عوض می‌شود. مسیریابی سیل‌گونه یعنی گره‌های نزدیک بسته‌های رمزشده را بازپخش می‌کنند.
- این نمونهٔ اولیه است، ممیزی امنیتی نشده و روی دستگاه واقعی آزمایش نشده است (بخش «آزمایش روی گوشی واقعی»).

### کتابخانه‌ها

همهٔ کتابخانه‌ها از Maven Central یا Google Maven گرفته شده‌اند (جدول در بخش انگلیسی). هیچ Firebase، FCM، Google Play services، Google Nearby، ابزار تحلیل یا گزارش خطا استفاده نمی‌شود.

شناسه‌های سرویس GATT، قالب چراغ محلی و طرح کلی رله/صف از توضیح پروتکل پروژهٔ mlmvpn الهام گرفته شده است؛ هیچ کدی کپی نشده است. Based on the mlmvpn project (github.com/mlmvpn/mlmvpn_android) for protocol design ideas (BLE service layout, local beacon framing, Nostr gift-wrap tag scheme).

### ساختن برنامه

پیش‌نیاز: JDK 17، Android SDK پلتفرم ۳۶ و build-tools 36.0.0، متغیر `ANDROID_HOME` (یا فایل `local.properties` با `sdk.dir`).

```bash
./gradlew assembleDebug
# خروجی: app/build/outputs/apk/debug/app-debug.apk
```

### آزمایش روی گوشی واقعی

مواردی که فقط روی دستگاه واقعی قابل آزمایند:

1. **مش بلوتوث:** تبلیغ، پویش، اتصال GATT بین دو گوشی، دست‌دادن Noise XX، توافق MTU و نوشتن قطعه‌ای، بازپخش از راه گوشی سوم.
2. **چراغ و پیوند وای‌فای محلی:** UDP ۴۷۷۳۲ روی شبکهٔ واقعی، پیوند TCP و نشانگر، دست‌دادن Noise.
3. **گفت‌وگوی زندهٔ Signal بین دو دستگاه:** بستهٔ پیش‌کلید از کارت QR، پیام اول، چرخش کلید، هشدار تغییر هویت، پخش و چرخش کلید فرستندهٔ گروه.
4. **SQLCipher و Android Keystore** روی دستگاه: ساخت کلید، مخزن مهرشده، باز شدن پایگاه داده پس از راه‌اندازی دوباره و بارگذاری کتابخانهٔ بومی.
5. **مسیر SOCKS اوربات** تا رله‌های عمومی واقعی (`wss://` روی 127.0.0.1:9050)، انتشار و باز کردن NIP-17 از راه رلهٔ واقعی، رفتار با تور خاموش و اوربات خاموش.
6. **رسانه:** انتخابگر عکس/فایل، سقف ۴۰ کیلوبایت، ضبط و پخش صدا، درخواست مجوزها.
7. **پاک‌سازی فوری** به‌طور کامل: سه ضربه، توقف سرویس، حذف فایل‌ها و نام مستعار Keystore، هویت تازه پس از آن.
8. **مجوز اعلان و سرویس پیش‌زمینه** در اندروید ۱۲ به بالا و بهینه‌سازی باتری.
9. **QR و پیوند:** نمایش QR روی یک گوشی و افزودن روی گوشی دیگر، پیوند `payam://` از برنامهٔ دیگر.
10. **زمان‌سنج نابودی خودکار** بین دو دستگاه و تلاش دوبارهٔ صف در قطعی واقعی شبکه.
