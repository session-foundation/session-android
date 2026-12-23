# Session Android threat model

## What this project does

Session is an end-to-end encrypted messenger with no phone number or email sign-up. Messages travel
over onion requests and wait in a swarm of service nodes until the recipient's devices collect them.
This is the Android app. Its cryptography, config sync and protocol decoding come from libsession, a
C++ library reached through a Kotlin and JNI wrapper; the app makes its own network requests.

Session's promise to users is that message content, contact lists and account data are readable
only by the user's own devices and the intended recipients, and that the network learns as little
metadata as possible. A bug matters in proportion to how much of that promise it breaks.

## Where untrusted input enters

Treat every byte that arrives from outside the app as attacker-controlled. Paths below are relative
to `app/src/main/java/`.

- **Messages from other users**, one-to-one, closed-group and community:
  `org/session/libsession/messaging/sending_receiving/` (`MessageParser`, `ReceivedMessageProcessor`,
  `pollers/`) and `org/thoughtcrime/securesms/groups/` (`GroupPoller`).
- **Push notifications**: `org/thoughtcrime/securesms/notifications/PushReceiver.kt`.
- **Config messages** from the user's other devices and from other members of a closed group:
  `org/thoughtcrime/securesms/dependencies/ConfigFactory.kt` and `configs/`.
- **Service-node, file server, community server and Pro backend responses**:
  `org/thoughtcrime/securesms/api/` (`onion/OnionSessionApiExecutor.kt` among them) and
  `org/thoughtcrime/securesms/pro/`.
- **Attachments and media**: download and decryption
  (`org/session/libsession/messaging/jobs/AttachmentDownloadJob.kt`,
  `org/session/libsignal/streams/`), then decoding of images, GIFs, video and audio for display,
  including profile pictures.
- **Link previews**: HTML, metadata and images from a website
  (`org/thoughtcrime/securesms/linkpreview/`).
- **Text a user is given by someone else**: message bodies and display names as rendered, links,
  community URLs (`org/session/libsession/utilities/CommunityUrlParser.kt`), QR codes, Session IDs.
- **Other apps on the device**: the exported components in `AndroidManifest.xml`. `ShareActivity`
  receives shared text and files; the launcher aliases, `ShortcutLauncherActivity` and the exported
  receivers receive intents.
- **Calls**: signalling messages and the peer connection
  (`org/thoughtcrime/securesms/webrtc/`).

## Adversaries

In scope:

- **Any other Session user**, including strangers who send a message request, members of a group or
  community the victim is in, and call partners.
- **A malicious service node**, including one in the victim's swarm or on an onion path. It can
  drop, delay, replay, reorder and re-date stored messages, and return arbitrary responses, but it
  cannot sign as a user.
- **A malicious community, file or Pro server**, or anything able to answer in its place, and **a
  malicious website** that a link preview is made for.
- **Another app on the same device** without special privileges, using exported components, intents,
  shared files or the clipboard.
- **A passive network observer.**

Out of scope:

- A fully compromised device: root, an unlocked bootloader, malware with accessibility or debugging
  rights, or an attacker holding the unlocked phone. (Secrets the app leaves where they do not belong,
  such as logs, shared storage or backups, are in scope.)
- The debug, QA and `releaseWithDebugMenu` builds, and features that only they enable. Users get the
  `release` build. `ALLOW_QA_LAUNCH_CONFIG` is compiled off there, and a way around that is a finding.

Accepted by design, so not findings on their own:

- Anything the holder of an account's recovery password can do. One-to-one messages are encrypted to
  the account's long-term key, without forward secrecy, so the recovery password decrypts past and
  future messages.
- A community server, and everyone in the community, reading what is posted there. Community messages
  are not end-to-end encrypted. Direct messages sent through a community server are.
- Requests that skip onion routing once the user has turned the feature on, which the app warns about:
  link previews contact the linked site, GIF search contacts Giphy, and voice and video calls show
  the user's IP address to the call partner and to a Session Foundation server. The same request
  happening while the feature is off, or before the user accepts a call, is a finding.
- Google or Huawei learning that a device received a notification, when the user chose Fast Mode. The
  notification's content is encrypted.
- Denial of service that the protocol cannot prevent: a swarm withholding all messages, a server
  refusing to answer, flooding with valid traffic.

## Components that matter most / least

Most:
- Receiving: parsing, sender and permission checks, and what each message type is allowed to change.
- The JNI wrapper in `/opt/libsession-util-android/library/src/main/cpp`, where a wrong length or
  lifetime turns remote data into memory corruption.
- Attachment and media handling, since a contact can send any file.
- Exported components and content providers.
- Storage of keys and the database password (`DatabaseSecretProvider`, `LoginStateRepository`).

Least:
- Tests, build scripts and CI configuration.
- Generated strings (`res/values*/strings.xml`).
- Third-party libraries: report a bug there to its own project. It is in scope here only when the
  defect is in how the app uses the library.
- libsession's own code, under `/opt/libsession-util-android/libsession-util`. It is enrolled
  separately as `libsession-1x`. Report a defect in it here only when reaching it depends on the app
  or on the wrapper.

## How to exercise it

- The image has no emulator and no device. What runs is the build and the JVM unit tests:
  `./gradlew :app:testPlayDebugUnitTest`, or one class with `--tests '*MessageParser*'`. Some tests use
  Robolectric, which stands in for the Android framework.
- Gradle is set to offline mode. `./gradlew :app:assemblePlayDebug` rebuilds the app, including the
  JNI wrapper and libsession from `/opt/libsession-util-android`, for x86_64 only. The first
  Gradle build after a C++ edit compiles all the native code again, about 12 minutes on 2 CPUs; later
  ones recompile only what changed. To check a C++ edit in seconds, skip Gradle:
  `/opt/android-sdk/cmake/3.22.1/bin/ninja -C /opt/libsession-util-android/library/.cxx/Debug/*/x86_64 session_util`.
- The wrapper and libsession are checked out at the version the app pins. They normally arrive as a
  prebuilt AAR, so a change there belongs in the `libsession-util-android` repository.
- `ARCHITECTURE.md` describes the message pipeline, networking and storage.

## How we rate severity

<!-- PROPOSAL: the scale agreed for libsession, extended with app-level cases. Not yet approved. -->

Rate by what an in-scope adversary achieves, not by bug class alone.

- **Critical**
  - Code execution, or a memory-corruption bug with a credible path to it, reachable remotely
    without user interaction (a received message, config, image, swarm or server response).
  - Disclosure of message plaintext, or of private key material (recovery password, account keys,
    group keys), to a party not entitled to it.
  - Forging a message or config that the victim accepts as authentic from someone else; joining a
    closed group without being admitted.
- **High**
  - Code execution that needs one ordinary action from the user, such as opening a conversation, an
    attachment or a link.
  - Memory-safety bugs (out-of-bounds read or write, use-after-free, double free, uninitialised
    read) reachable from untrusted input, without a demonstrated exploit.
  - Changing closed-group membership or keys without the rights the design requires.
  - Another app, without special privileges, reading messages, keys or attachments, or acting as the
    user without their confirmation.
  - Persistent denial of service: input that crashes or wedges the app on every start, or permanently
    breaks a conversation or group.
- **Medium**
  - Transient remote denial of service: a crash, hang or excessive memory or CPU use that a restart
    clears.
  - Metadata disclosure beyond the accepted cases above: who a user talks to, group membership, or an
    IP address leak around onion routing, such as a message that makes the app contact a server of
    the sender's choosing.
  - State a malicious service node can corrupt by replaying or re-dating messages, when the app
    recovers on its own.
  - Misleading the user about who sent something or where a link leads, when the user could still
    notice.
- **Low**
  - Bugs that need an unlocked device in the attacker's hands; leaks of non-secret data to logs;
    hardening gaps with no demonstrated impact.
