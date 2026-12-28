### What is Graffiti?

**Graffiti** is a secure, serverless, peer-to-peer (P2P) messaging application designed for absolute privacy and digital sovereignty. Unlike typical chat apps (such as WhatsApp, Telegram, or Discord) that route messages through central company servers, Graffiti connects you directly to other people.

Every text message and file shared on Graffiti is encrypted end-to-end (E2EE) on your device before it ever leaves. It is stored on your local disk, keeping you in complete control of your data.

------

### Key Features from a User's Perspective

- **True Peer-to-Peer Connections:** You can stat a local server port with one click, allowing nearby users to discover your node automatically or connect to you directly using your IP address and port.
- **End-to-End Encryption by Default:** Graffiti uses cryptographic keys (public/private key pairs) for identities. Only the specific recipient you select can decrypt and read your messages.
- **Portable Cryptographic Identities:** Generate cryptographically random P-521 identities, back them up or share Topic Identities via passphrase-protected `.gsk` files, and export or import public-key Peer files for direct messaging and peer-assisted caching. You can manage multiple identities simultaneously (e.g., separate profiles for different topics, forums, or personas).
- **Store-and-Forward Relays:** If you want to communicate with someone who isn't online at the same time as you, you can connect to a shared **Relay**. The relay securely caches the encrypted message (which the relay cannot read) and delivers it to your peer when they log on and sync.
- **Local Discovery:** Graffiti automatically scans your local network using multicast discovery, making it easy to find and chat with other users on the same Wi-Fi network without configuring anything.
- **Granular Storage Control:** Because your messages are stored locally on your device, Graffiti gives you full transparency over your storage. You can set strict storage quotas (in MB), see exactly how much space is being used, and purge cached storage instantly.

------

### Why You Would Want to Use Graffiti

1. **Absolute Privacy & Censorship Resistance** Since there is no central database or corporation running Graffiti, there is no one tracking your metadata, harvesting your contacts, or analyzing your communication patterns. There are no servers to be shut down or blocked by external entities.
2. **Offline & Local Mesh Communication** If the internet goes down, you can still communicate. Because Graffiti can discover and connect to peers over local Wi-Fi or LAN networks automatically, it is perfect for local mesh communication in emergencies, remote areas, or offline events.
3. **Total Control of Your Digital Footprint** With Graffiti, you decide exactly how long messages are stored on your device and how much storage space they can take. You can export or delete your identities and peer keys at any time, leaving no digital trace on the web.
4. **Asynchronous P2P Messaging** Pure P2P networks usually require both users to be online at the same time to chat. Graffiti solves this with secure, zero-knowledge Relays—allowing you to drop off encrypted notes for friends that they can pick up when they connect, without compromising privacy.

Graffiti is written in Kotlin and Java and is currently tested on Windows and Android. It can theoretically run on any JVM capable OS and on Android.

### Download:

- [Windows](https://www.res0nance.cc/graffiti/graffiti.zip)
- [Android](https://www.res0nance.cc/graffiti/graffiti.apk)

### Documentation

[How to use Graffiti](https://www.res0nance.cc/graffiti/graffiti-doc.html)

---

### Building Android from Source

This repository pulls in `GraffitiCore` and `R3` as Git submodules under `external/` and compiles their Kotlin/Java sources and TypeScript web UI directly during the Gradle build.

#### Prerequisites
- **Git** (with submodule support)
- **Android SDK** (compileSdk 37, minSdk 33) and **JDK** compatible with Gradle 9.9.1 / AGP 9.5.3
- **Node.js / `npx`** (with TypeScript available so `npx tsc` can run)

#### Clone and Build
```bash
git clone --recurse-submodules https://github.com/res0nance-x/Graffiti-Android.git
cd Graffiti-Android

# Build debug APK
./gradlew :app:assembleDebug
```
*(On Windows, use `.\gradlew.bat :app:assembleDebug`.)*

If you already cloned without submodules:
```bash
git submodule update --init --recursive
```

#### Using Local Checkouts (Optional)
For active development across repos, you can override the submodule paths without modifying tracked files by passing Gradle properties:
```bash
./gradlew :app:assembleDebug \
  -PgraffitiCoreDir=/path/to/GraffitiCore \
  -Pr3Dir=/path/to/R3
```
Or add them to `local.properties`:
```properties
graffitiCoreDir=D:/IdeaProjects/GraffitiCore
r3Dir=D:/IdeaProjects/R3
```

---

### Architectural Hierarchy Diagram

```mermaid
graph TD
    classDef foundation fill:#1e293b,stroke:#3b82f6,stroke-width:2px,color:#fff;
    classDef core fill:#0f172a,stroke:#8b5cf6,stroke-width:2px,color:#fff;
    classDef app fill:#022c22,stroke:#10b981,stroke-width:2px,color:#fff;
    classDef ext fill:#3f3f46,stroke:#71717a,stroke-width:1px,color:#eee;

    subgraph FoundationLayer ["1. Foundation Layer"]
        R3["R3 (JDK 25 / Kotlin 2.4.0)<br/>Networking, Crypto, HTTP, Pack, UPnP, I/O"]:::foundation
        NanoHTTPD["Embedded NanoHTTPD<br/>(HTTP & WebSocket Engine)"]:::ext
        R3JSON["Embedded JSON Engine<br/>(r3.org.json)"]:::ext
        NanoHTTPD --> R3
        R3JSON --> R3
    end

    subgraph CoreLayer ["2. Shared Core & Web Protocol"]
        GraffitiCore["GraffitiCore (JDK 25 / Kotlin 2.4.0)<br/>P2P Protocol, REST API, Messages, Encryption"]:::core
        WebAssets["Web Frontend Assets & TypeScript<br/>(HTML, CSS, JS/TS compiled via npx tsc)"]:::core
        R3 -->|implementation| GraffitiCore
        WebAssets --> GraffitiCore
    end

    subgraph PCApp ["3a. Graffiti PC (Desktop / Windows)"]
        GraffitiPC["Graffiti PC (Desktop Application)<br/>Launcher, Native WebView, Desktop Pack Manager"]:::app
        JNA["JNA & JNA Platform 5.14.0"]:::ext
        NativeBin["Native Binaries (lib/)<br/>WebView2Loader.dll, webview.dll, FileSelector.exe"]:::ext
        
        GraffitiCore -->|Gradle includeBuild| GraffitiPC
        R3 -->|Gradle includeBuild| GraffitiPC
        WebAssets -.->|copyWeb task| GraffitiPC
        JNA --> GraffitiPC
        NativeBin --> GraffitiPC
    end

    subgraph AndroidApp ["3b. Graffiti Android (Mobile / Android 13+)"]
        GraffitiAndroid["Graffiti Android (Mobile Application)<br/>GraffitiService, PackMediaPlaybackService, Activities"]:::app
        AndroidX["AndroidX Core KTX 1.19.0<br/>Lifecycle 2.11.0, Activity 1.10.1, Browser 1.10.0"]:::ext
        
        GraffitiCore -->|sourceSets java.srcDirs| GraffitiAndroid
        R3 -->|sourceSets java.srcDirs| GraffitiAndroid
        WebAssets -.->|sourceSets assets.srcDirs| GraffitiAndroid
        AndroidX --> GraffitiAndroid
    end
```

---

### Detailed Dependency Hierarchy

#### 1. Foundation: R3
`R3` is the base layer providing networking primitives, cryptography, content handling, UPnP port mapping, and lightweight HTTP/WebSocket serving.

* **Embedded/Vendorized Packages**:
  * `org.nanohttpd.*`: Lightweight HTTP server & WebSocket engine R3/src/main/kotlin/r3/http/WebServer.kt.
  * `r3.org.json.*`: JSON parser and object serialization.
* **Core Subsystems Provided**:
  * `r3.net`: Socket, IP discovery, and JSON communication.
  * `r3.http`: Request routing, captive portal, range requests, file and resource handlers.
  * `r3.pack`: Pack file format packaging, hashing, and streaming.
  * `r3.encryption` & `r3.pke`: Asymmetric and symmetric cryptography (AES, RSA, ECC).
  * `r3.upnp`: UPnP Gateway discovery and NAT port mapping.

---

#### 2. Shared Protocol & Web UI: GraffitiCore
`GraffitiCore` implements the P2P networking protocols, the REST/HTTP API layer, and houses the cross-platform Web application assets.

* **Web UI & Build Tooling**:
  * Built with TypeScript (ES2022 output) via Gradle task `compileTypescript` (`npx tsc`).
* **Core Subsystems Provided**:
  * `r3.graffiti.GraffitiP2P`: Mesh peer discovery, ping/pong, challenge-response, content synchronization.
  * `r3.graffiti.GraffitiAPI`: HTTP/JSON REST API serving peer status, identity, messages, and storage.
  * `r3.graffiti.*`: Message types (`ChallengeMessage`, `ContentRequestMessage`, `EncryptedContentMessage`, etc.).

---

#### 3. Desktop Application: Graffiti-PC

A standalone Windows desktop application packaged as an app-image using `jpackage`.

* **External Maven Dependencies**:
  * `net.java.dev.jna:jna:5.14.0` (Java Native Access)
  * `net.java.dev.jna:jna-platform:5.14.0` (Windows Win32 platform bindings)
* **Native Binaries & Bundled Libraries**:
  * `WebView2Loader.dll`: Microsoft Edge WebView2 runtime loader.
  * `webview.dll`: Native C/C++ WebView wrapper.
  * `FileSelector.exe`: Native Windows file picker helper.
  * `jna-5.18.1.jar` and `jna-platform-5.18.1.jar`: Bundled local JNA fallback jars.
* **Asset Integration**:
  * Gradle task `copyWeb` copies `../GraffitiCore/src/main/resources/web` into `build/libs/web` so the embedded local server can serve it to WebView2.

---

#### 4. Mobile Application: Graffiti-Android
An Android application (minSdk 33, targetSdk 37, compileSdk 37) utilizing WebViews and foreground services.

* **Linkage to `R3` and `GraffitiCore`**:
  Instead of Gradle composite builds or JAR artifacts, the Android project uses Git submodules under `external/` (`external/GraffitiCore` and `external/R3`, overridable via `graffitiCoreDir` / `r3Dir` in Gradle properties or `local.properties`) and **directly compiles their source trees**:
  ```kotlin
  sourceSets {
      getByName("main") {
          java.directories.add(graffitiCoreDir.resolve("src/main/kotlin").path)
          java.directories.add(r3Dir.resolve("src/main/kotlin").path)
          kotlin.directories.add(graffitiCoreDir.resolve("src/main/kotlin").path)
          kotlin.directories.add(r3Dir.resolve("src/main/kotlin").path)
      }
  }
  ```
  Web assets are generated per variant via AGP's Variant API (`addGeneratedSourceDirectory`) into `app/build/generated/assets/`: static files are synced by `copy<Variant>StaticWebAssets`, TypeScript is compiled via `compile<Variant>Typescript` (`npx tsc`), and `build-date.txt` is written by `generate<Variant>BuildDate`.
* **External Maven / Jetpack Dependencies**
  * **AndroidX & Architecture**:
    * `androidx.core:core-ktx:1.19.0`
    * `androidx.lifecycle:lifecycle-runtime-ktx:2.11.0`
    * `androidx.activity:activity-ktx:1.10.1`
    * `androidx.browser:browser:1.10.0` (Custom Tabs)
  * **Testing**:
    * `junit:junit:4.13.2`
    * `androidx.test.ext:junit:1.3.0`
    * `androidx.test.espresso:espresso-core:3.7.0`
* **Android-Specific Subsystems**:
  * Graffiti-Android/app/src/main/java/r3/graffiti/GraffitiService.kt: Foreground service keeping `GraffitiP2P` and local `WebServer` alive with WiFi locks and notification management.
  * Graffiti-Android/app/src/main/java/r3/graffiti/PackMediaPlaybackService.kt: Background playback service for streaming pack media.
  * Graffiti-Android/app/src/main/java/r3/graffiti/WebViewActivity.kt: Fullscreen WebView rendering `index.html` from assets.
  * Graffiti-Android/app/src/main/java/r3/graffiti/PackViewActivity.kt: View and WebView UI for inspecting and downloading packs.
  * Graffiti-Android/app/src/main/java/r3/graffiti/UriSource.kt: Android Storage Access Framework (SAF) adapter for R3 streaming.

---

### License

This project is licensed under the [MIT License](LICENSE).

Embedded third-party components in the shared `R3` and `GraffitiCore` source trees retain their original open-source licenses:
- `org.nanohttpd.*` (NanoHTTPD / NanoWSD): **BSD 3-Clause License** (`WebSocketManager.kt` is original MIT-licensed code)
- `r3.org.json.*` (JSON-java): **Public Domain**
- `r3.upnp.*` (WaifUPnP): **GNU Lesser General Public License v2.1 or later (`LGPL-2.1-or-later`)**
- `font/GMF.woff2` (Material Symbols Outlined) & AndroidX libraries: **Apache License 2.0**

See [THIRD-PARTY-NOTICES.md](THIRD-PARTY-NOTICES.md) for full license texts and attribution details.

