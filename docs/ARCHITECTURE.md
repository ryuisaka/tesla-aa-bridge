# Tesla Model Y (MCU2) Android Auto Web Bridge — Architecture Specification

## 1. 시스템 개요 및 목표 제약

### 1.1 목적
별도의 하드웨어 동글이나 안드로이드 루팅 없이, 2021년형 미국산 Tesla Model Y(Intel Atom / MCU2) 중앙 브라우저에서 삼성 갤럭시 스마트폰의 실제 Android Auto(AAP) 화면을 출력하고 터치로 제어하는 개인용(사이드로딩) 안드로이드 앱(`TeslaAABridge`)을 구현한다.

### 1.2 대상 환경 및 제약 조건
- **차량 (Client)**: 2021 Tesla Model Y, Intel Atom (MCU2) 프로세서, Chromium 기반 내장 브라우저
  - RFC 1918 사설 IP(`192.168.x.x`, `10.x.x.x`, `172.16.x.x`) 접속 차단 정책 존재
  - 주행(Drive) 모드에서 음소거되지 않은 `<video>` 재생 제한 가능성 존재
  - MCU2 CPU 여유가 제한적이므로 브라우저 측 소프트웨어 디코딩·JS 먹싱 부하를 최소화하고 하드웨어 H.264 디코딩 경로를 강제해야 함
- **스마트폰 (Host)**: 삼성 갤럭시 (Android 14 이상, Kotlin / Coroutines), 플레이스토어 배포 없음(개인 APK 사이드로딩)
- **오디오 경로 분리**: 모든 오디오(내비 안내, 음악, 통화)는 차량 블루투스(A2DP/HFP)로 직접 처리한다. 본 앱은 영상(H.264)과 터치 입력만 Wi-Fi 핫스팟을 통해 중계하며, 브라우저의 `<video>` 요소는 항상 `muted` 상태를 유지한다.

### 1.3 핵심 품질 속성 시나리오 (QAS)

| 품질 속성 | 시나리오 | 목표 기준 (Measurable Target) | 아키텍처 전술 |
|---|---|---|---|
| 저지연성 (Latency) | 주행 중 지도 패닝 및 터치 입력 발생 시 | Glass-to-Glass 영상 지연 200ms 이하, 터치 반응 100ms 이하 | Zero-Transcoding(재인코딩 금지), 서버 측 초경량 fMP4 패킹, 클라이언트 버퍼 Drift 보정 |
| 자원 효율성 (MCU2 Stability) | Intel Atom 브라우저에서 1시간 이상 연속 주행 시 | 브라우저 OOM 크래시 0건, 720p@30fps 유지 | H.264 Baseline/Main HW 디코딩 유도, SourceBuffer 주기적 과거 구간 삭제, Backpressure 시 비키프레임 드롭 |
| 연결 복원력 (Reliability) | 브라우저 새로고침 또는 핫스팟 일시 끊김 발생 시 | 재접속 후 2초 이내 영상 자동 복구 | SPS/PPS init 세그먼트 캐싱 + 신규 클라이언트 접속 시 AA VideoFocus 토글로 IDR 강제 요청 |
| 네트워크 무간섭 (Isolation) | 로컬 VPN 활성화 상태로 주행 중 | 스마트폰의 셀룰러/인터넷 및 테슬라 외부 인터넷 통신 영향 없음 | VpnService에 `198.18.0.1/32` 주소만 할당, `0.0.0.0/0` 기본 라우트 절대 미추가 |

## 2. 시스템 컨텍스트 및 C&C 아키텍처

```mermaid
flowchart LR
    subgraph Galaxy["Samsung Galaxy (Host / Android 14+)"]
        AA["Android Auto App<br/>(Head Unit Server)<br/>TCP 127.0.0.1:5277"]

        subgraph App["TeslaAABridge App (ForegroundService)"]
            AAP[":aap-core<br/>AAP Client / TLS 1.2<br/>Protobuf Channel Router"]
            PIPE[":media-pipeline<br/>Annex-B Scanner<br/>fMP4 Live Muxer"]
            WEB[":web-server<br/>Ktor CIO HTTP + WS<br/>0.0.0.0:8080"]
            VPN["LocalAddressVpnService<br/>tun0: 198.18.0.1/32<br/>(No Default Route)"]
            UI[":app UI (Compose)<br/>Status / Settings / Local Preview"]
        end

        HS["Mobile Hotspot (5GHz)<br/>Gateway & Routing"]
    end

    subgraph Tesla["Tesla Model Y (Intel Atom / MCU2)"]
        BR["Chromium Browser<br/>http://198.18.0.1:8080<br/>MSE Video (muted) + Pointer Events"]
        BT["Vehicle Bluetooth<br/>(A2DP / HFP Audio)"]
    end

    AA <-->|"AAP Frames (TLS + Protobuf)<br/>H.264 Annex-B / Touch / ACK"| AAP
    AAP -->|"Raw H.264 NAL + Timestamp"| PIPE
    PIPE -->|"fMP4 Init & moof/mdat Chunks"| WEB
    WEB -->|"Normalized Touch Events"| AAP
    UI -.->|"Control / StateFlow"| AAP
    UI -.->|"Start / Stop"| VPN
    WEB <--> HS
    VPN -.->|"Kernel Local IP Binding"| HS
    HS <-->|"HTTP GET / & WS /ws<br/>via 198.18.0.1:8080"| BR
    AA -.->|"Audio Bypass (OS Managed)"| BT
```

## 3. Gradle 멀티 모듈 및 패키지 구조

단위 테스트(JVM)와 안드로이드 계층을 분리해 빠르게 검증할 수 있도록 순수 Kotlin 모듈과 Android 모듈을 엄격히 분리한다.

```text
tesla-aa-bridge/
├── build.gradle.kts
├── settings.gradle.kts
├── gradle/libs.versions.toml
├── docs/
│   └── ARCHITECTURE.md
├── third_party/
│   └── open-android-auto/          # oaa/*.proto 및 docs 벤더링
├── protocol-proto/                 # [JVM/JavaLite] Protobuf 코드 생성 전용 모듈
│   └── src/main/proto/oaa/         # control, av, video, input, sensor, audio, common
├── aap-core/                       # [Pure Kotlin JVM] AAP 프로토콜 엔진 (안드로이드 의존성 0)
│   └── src/main/kotlin/com/teslaaa/aap/
│       ├── transport/              # TcpAapTransport.kt, AapFrameCodec.kt
│       ├── crypto/                 # AapTlsEngine.kt (SSLEngine 래퍼), HeadUnitCertProvider.kt
│       ├── session/                # AapSessionStateMachine.kt, ChannelRouter.kt
│       ├── channel/                # ControlChannel, VideoSinkChannel, InputSourceChannel, SensorChannel, AudioFocusHandler
│       └── model/                  # VideoConfig, TouchInput, SessionState
├── media-pipeline/                 # [Pure Kotlin JVM] H.264 파싱 및 fMP4 실시간 먹싱
│   └── src/main/kotlin/com/teslaaa/media/
│       ├── AnnexBParser.kt         # Start-code 분리, NAL 타입 판별, SPS/PPS 추출
│       ├── SpsParser.kt            # avc1.PPCCLL 코덱 문자열 & 해상도 메타 추출
│       ├── Fmp4Muxer.kt            # ftyp+moov 생성, Access Unit -> moof+mdat(AVCC) 변환
│       └── StreamBroadcaster.kt    # Init 캐싱, 키프레임 동기화, Backpressure 드롭 정책
├── web-server/                     # [Pure Kotlin JVM] 내장 HTTP/WS 서버 및 프론트엔드 정적 자산
│   └── src/main/
│       ├── kotlin/com/teslaaa/web/
│       │   ├── EmbeddedWebServer.kt # Ktor CIO (HTTP + WebSocket)
│       │   └── WsProtocol.kt        # 바이너리 비디오/터치 패킷 인코딩·디코딩
│       └── resources/web/
│           ├── index.html           # 풀스크린 뷰포트 & 상태 오버레이
│           ├── player.js            # MSE SourceBuffer + Drift Guard + 메모리 트리밍
│           └── touch.js             # Pointer Events, 레터박스 좌표 보정, Touch-Slop 필터
└── app/                            # [Android App] 서비스 오케스트레이션, VPN, Compose UI
    └── src/main/
        ├── AndroidManifest.xml
        ├── res/raw/                 # hu_cert.pem, hu_key.pem (개발/테스트용 HU 인증서)
        └── kotlin/com/teslaaa/app/
            ├── service/
            │   ├── AaBridgeService.kt        # ForegroundService, 전체 파이프라인 수명주기 관리
            │   └── LocalAddressVpnService.kt # VpnService (198.18.0.1/32)
            ├── ui/
            │   ├── MainActivity.kt           # 권한 요청, VPN Consent, Compose 호스트
            │   ├── DashboardScreen.kt        # 연결 상태, 설정(720p/480p, DPI, 야간모드), 로컬 프리뷰
            │   └── LocalPreviewActivity.kt   # 차량 없이 폰에서 검증하는 WebView 테스트 화면
            └── config/
                └── BridgePreferences.kt      # DataStore 기반 사용자 설정
```

### 3.1 기술 스택 및 주요 의존성
- **Language / SDK**: Kotlin 2.1+, Android `compileSdk = 35`, `minSdk = 31` (Android 12 이상), JVM Target 17
- **Concurrency**: `kotlinx-coroutines-core`, `kotlinx-coroutines-android`
- **Protobuf**: `com.google.protobuf:protobuf-javalite` + `com.google.protobuf` Gradle plugin
- **Embedded Server**: `io.ktor:ktor-server-cio`, `io.ktor:ktor-server-websockets`, `io.ktor:ktor-server-status-pages`
- **UI / Storage**: Jetpack Compose (Material 3), `androidx.datastore:datastore-preferences`
- **Testing**: JUnit 5, `kotlinx-coroutines-test`, MockK

## 4. 핵심 서브시스템 상세 명세

### 4.1 AAP 프로토콜 엔진 (`:aap-core`)

> **No Guessing Policy**: Android Auto 프로토콜의 `.proto` 스키마와 채널별 Message ID 열거형은 절대 임의로 추측해 작성하지 않는다. `https://github.com/mrmees/open-android-auto` (`oaa/` 디렉터리 및 `docs/interactions/`)를 기준 소스로 벤더링하고, 컴파일된 enum 상수를 직접 참조한다. 참고용 C++ 구현체로는 `https://github.com/f1xpl/aasdk`의 프레이밍 및 인증서 핸드셰이크 구조를 교차 검증한다.

#### A. Wire Frame 포맷 (Big-Endian)

| 오프셋 | 크기 | 필드 | 설명 |
|---|---|---|---|
| 0 | 1B | `channelId` | 채널 번호 (0 = Control, 1..N = SDP에서 선언한 채널 ID) |
| 1 | 1B | `flags` | 비트마스크: `0x01=FIRST`, `0x02=LAST`, `0x04=CONTROL_MSG`, `0x08=ENCRYPTED` |
| 2 | 2B | `payloadLength` | 현재 프레임의 페이로드 길이 (최대 16384 바이트 단위 분할 권장) |
| 4 (조건부) | 4B | `totalLength` | `FIRST=1`, `LAST=0`인 분할 메시지의 첫 프레임에만 포함 |
| 4 또는 8 | N B | `payload` | `ENCRYPTED=1`이면 프레임별 TLS 레코드 복호화 후 `[msgId: 2B BE][body]` |

- 단일 프레임 플래그: 비암호화 `0x03` (`FIRST | LAST`), 암호화 `0x0B` (`FIRST | LAST | ENCRYPTED`), 컨트롤 `0x0F` (`FIRST | LAST | CONTROL | ENCRYPTED`).
- 분할 재조립: 채널별로 `ByteArrayOutputStream` 버퍼를 유지하여 채널 간 인터리빙을 지원한다.

#### B. 세션 상태 머신

```mermaid
stateDiagram-v2
    [*] --> IDLE
    IDLE --> TCP_CONNECTING : Start Bridge
    TCP_CONNECTING --> VERSION_EXCHANGE : TCP Connected (127.0.0.1:5277)
    TCP_CONNECTING --> RETRY_WAIT : Connect Failed (AA Server Off)
    VERSION_EXCHANGE --> TLS_HANDSHAKE : VersionResponse OK (1.6 / 1.7)
    TLS_HANDSHAKE --> SERVICE_DISCOVERY : SSLEngine FINISHED + AuthComplete(OK)
    SERVICE_DISCOVERY --> CHANNEL_OPENING : SDP Response Sent
    CHANNEL_OPENING --> STREAMING : Video/Input/Sensor Channels Open + VideoFocus(PROJECTED)
    STREAMING --> STREAMING : H.264 Frame -> ACK / Ping -> Pong / Touch -> InputEvent
    STREAMING --> RETRY_WAIT : Socket EOF / Ping Timeout
    RETRY_WAIT --> TCP_CONNECTING : Backoff (2s)
    STREAMING --> IDLE : User Stop
```

#### C. TLS 1.2 핸드셰이크 (`AapTlsEngine`)
- TCP 소켓을 `SSLSocket`으로 직접 감싸지 않고, 평문 AAP 프레임(Channel 0, `SSL_HANDSHAKE` `0x0003`) 내부에 TLS 레코드를 캡슐화해 교환한다.
- `SSLContext.getInstance("TLSv1.2")`로 `SSLEngine`을 Client 모드(`useClientMode = true`)로 생성한다.
- 헤드유닛용 자체 서명 인증서/개인키(JVC Kenwood 테스트 키/인증서)를 KeyManager에 로드하고, 로컬 루프백 통신이므로 TrustManager는 서버 인증서를 신뢰하도록 구성한다.
- 핸드셰이크 완료 후 `AuthCompleteIndication(status = 0)`을 전송한다(`PLAIN`, `SPECIFIC` — `f1xpl/aasdk` 및 `opencardev/aasdk` 교차 검증 완료). 이후 제어/미디어 메시지는 `ENCRYPTED` 플래그(`0x08`)를 켜고 프레임 단위로 `SSLEngine.wrap/unwrap`을 거친다.

#### D. Service Discovery 선언 채널 스펙 (MCU2 최적화 프로파일)

| Channel ID | Service Type | 핵심 설정값 | 비고 |
|---|---|---|---|
| 0 | Control | Keep-alive Ping/Pong, AudioFocus 제어 | `PingRequest` 수신 즉시 `PingResponse` 반환 (수신 암호화 플래그 유지) |
| 1 | Sensor Source | `DRIVING_STATUS` (13), `NIGHT_DATA` (10) | `UNRESTRICTED` 전송 → 터치 키보드 입력 허용 |
| 2 | Video Sink (Media) | H.264 BP, `1280x720@30fps` (800x480 폴백), DPI 설정 가능 | `display_id = 0`, `display_type = MAIN` |
| 3 | Input Source | Touchscreen (`width x height`), Keycodes: HOME, BACK, SEARCH, MEDIA_PLAY_PAUSE, VOICE_ASSIST | `display_id = 0`, Video 해상도와 1:1 일치 |

- **AudioFocus 처리**: Control 채널로 `AudioFocusRequest`가 도착하면 `AudioFocusResponse(granted = true)`를 즉시 응답한다.
- **Video 흐름 제어**: `AVChannelSetupResponse`는 `media_status = AVChannelSetupStatus.OK` (wire value `2`), `max_unacked = 1`로 응답하고, Video 프레임 수신마다 `AVMediaAckIndication(session_id, ack_count = 1)`을 즉시 회신한다.

### 4.2 Zero-Transcoding 미디어 파이프라인 (`:media-pipeline`)
- **Annex-B NAL 파싱 (`AnnexBParser`)**: `0x00000001` 및 `0x000001` 스타트 코드를 분리하여 SPS(7), PPS(8), IDR(5), Non-IDR(1), SEI(6), AUD(9)를 판별한다.
- **코덱 문자열 및 해상도 추출 (`SpsParser`)**: RBSP 언이스케이프 및 Exp-Golomb 디코딩으로 `avc1.PPCCLL` 문자열과 실제 width/height를 추출한다.
- **fMP4 먹싱 (`Fmp4Muxer`)**: Timescale `90000` 고정. `ftyp+moov` Init 세그먼트(High profile `avcC` 확장 포함)와 프레임당 `moof(mfhd/traf/tfhd/tfdt v1/trun)+mdat(AVCC)` 세그먼트를 생성한다.
- **동기화 및 Backpressure (`StreamBroadcaster`)**: 신규 클라이언트 접속 시 `config` + 캐시된 `init` 전송 후 `awaitingKeyframe` 상태로 전환하고 강제 키프레임 요청을 트리거한다. 클라이언트별 미디어 큐(`capacity = 4`)가 가득 차면 비키프레임을 폐기하고 다음 IDR에서 복구한다.

### 4.3 내장 웹 서버 및 MCU2 브라우저 클라이언트 (`:web-server`)
- **HTTP / WebSocket**: Ktor CIO (`0.0.0.0:8080`), `GET /`, `GET /player.js`, `GET /touch.js` (오프라인 내장 자산), `GET /health`, `WS /ws`
- **Server → Client (Binary)**: `0x01` + Init Segment, `0x02` + Media Fragment
- **Server → Client (Text JSON)**: `{"type":"config","codec":"...","width":1280,"height":720}`, `{"type":"status","state":"...","aaConnected":true}`
- **Client → Server (Binary, 10 Bytes)**: `[0x10][action][pointerId][0][x:u16BE][y:u16BE][seq:u16BE]`
- **Client → Server (Text JSON)**: `{"type":"request_keyframe"}`, `{"type":"key","keycode":"HOME|BACK|VOICE|MEDIA_PLAY_PAUSE"}`
- **MCU2 브라우저 최적화**: `<video autoplay muted playsinline>`, FIFO `appendQueue`, 200ms Drift Guard (`lag > 0.25 -> end - 0.05`), 5s 버퍼 트리밍 (`currentTime >= 10 -> remove(0, currentTime - 5)`), `object-fit: contain` 레터박스 좌표 보정, 8px Touch-Slop 필터, 16ms `pointermove` 스로틀, 지수 백오프 재연결(1s→2s→3s).

### 4.4 로컬 VPN 및 안드로이드 서비스 계층 (`:app`)
- **`LocalAddressVpnService`**: `setSession("TeslaAABridge")`, `setMtu(1500)`, `addAddress("198.18.0.1", 32)`, `addRoute("0.0.0.0", 0)` 절대 미호출.
- **`AaBridgeService`**: ForegroundService (`specialUse`), `PARTIAL_WAKE_LOCK` + `WIFI_MODE_FULL_LOW_LATENCY`, 단일 `SupervisorJob() + Dispatchers.IO` 스코프로 전체 파이프라인 수명주기 관리.
- **UI**: Jetpack Compose Material 3 `DashboardScreen` (Start/Stop, 4종 상태 카드, `http://198.18.0.1:8080` 안내, 해상도/DPI/야간모드 설정, 배터리 최적화 제외 버튼, 로컬 프리뷰) 및 `LocalPreviewActivity` (`WebView` → `http://127.0.0.1:8080`).

## 5. 핵심 동작 시퀀스 다이어그램

### 5.1 시작 및 AAP 세션 수립

```mermaid
sequenceDiagram
    autonumber
    participant User
    participant Service as AaBridgeService
    participant VPN as LocalAddressVpnService
    participant AAP as :aap-core
    participant AA as Android Auto (127.0.0.1:5277)
    participant Web as :web-server (:8080)

    User->>Service: Start Bridge
    Service->>VPN: establish(198.18.0.1/32, no default route)
    Service->>Web: Start Ktor CIO Server (0.0.0.0:8080)
    Service->>AAP: Connect TCP 127.0.0.1:5277
    AAP->>AA: VersionRequest (1.6) [Plain]
    AA-->>AAP: VersionResponse (OK) [Plain]
    loop TLS 1.2 Handshake
        AAP->>AA: SSL_HANDSHAKE (SSLEngine wrap)
        AA-->>AAP: SSL_HANDSHAKE (SSLEngine unwrap)
    end
    AAP->>AA: AuthComplete (OK) [Plain]
    AA-->>AAP: ServiceDiscoveryRequest [Encrypted]
    AAP->>AA: ServiceDiscoveryResponse (Sensor Ch1, Video Ch2 720p30, Input Ch3)
    AA-->>AAP: ChannelOpenRequest (Ch 1, 2, 3)
    AAP->>AA: ChannelOpenResponse (OK)
    AA-->>AAP: AVSetupRequest (Ch 2)
    AAP->>AA: AVSetupResponse (STATUS_OK=2, maxUnacked=1)
    AAP->>AA: VideoFocusIndication (PROJECTED)
    AA-->>AAP: AVStartIndication + H.264 SPS/PPS + IDR
    AAP->>AA: AVMediaAckIndication (ackCount=1)
```

### 5.2 테슬라 브라우저 접속, 영상 스트리밍 및 터치 역전송

```mermaid
sequenceDiagram
    autonumber
    participant Tesla as Model Y Browser (MCU2)
    participant Web as :web-server
    participant Pipe as :media-pipeline
    participant AAP as :aap-core
    participant AA as Android Auto

    Tesla->>Web: GET http://198.18.0.1:8080/
    Web-->>Tesla: index.html + player.js + touch.js
    Tesla->>Web: WS Upgrade /ws
    Web-->>Tesla: JSON {"type":"config","codec":"avc1.xxxx","width":1280,"height":720}
    Web-->>Tesla: Binary [0x01 + Cached fMP4 Init Segment]
    Web->>AAP: Request Keyframe (VideoFocus refresh)
    AA-->>AAP: H.264 IDR Frame (Annex-B)
    AAP->>AA: AVMediaAckIndication
    AAP->>Pipe: onAnnexBData(nalBytes, timestampUs)
    Pipe->>Pipe: Annex-B -> AVCC + Build moof/mdat
    Pipe-->>Web: MediaFragment(isKeyFrame=true, fmp4Bytes)
    Web-->>Tesla: Binary [0x02 + fMP4 Fragment]
    Tesla->>Tesla: SourceBuffer.appendBuffer() -> HW Decode

    Note over Tesla,AA: 터치 입력 루프
    Tesla->>Web: Binary [0x10, DOWN, ptrId=0, x=640, y=360]
    Web->>AAP: sendTouch(DOWN, 0, 640, 360)
    AAP->>AA: InputEventIndication (TouchEvent Protobuf)
```

## 6. 구현 로드맵 및 검증 기준 (Milestone Plan)

1. **Milestone 1**: 프로젝트 스캐폴딩 & `:protocol-proto` (`./gradlew :protocol-proto:build`)
2. **Milestone 2**: `:media-pipeline` 구현 및 JVM 단위 테스트 + `ffprobe`/`ffmpeg` 검증 (`./gradlew :media-pipeline:test`)
3. **Milestone 3**: `:aap-core` 프로토콜 엔진 구현 및 Loopback Mock AA Server 통합 테스트 (`./gradlew :aap-core:test`)
4. **Milestone 4**: `:web-server` + SPA 프론트엔드 + `:app` 조립 및 `./gradlew test assembleDebug` 통과
5. **Milestone 5**: Tesla Model Y (MCU2) 실차 검증 체크리스트
   - [ ] 갤럭시 모바일 핫스팟 활성화 (5GHz, WPA2-Personal 호환 확인)
   - [ ] Model Y Wi-Fi 연결 및 `Remain connected in Drive` 체크
   - [ ] Model Y 블루투스 페어링 및 차량 오디오 소스 = 블루투스 확인
   - [ ] Model Y 브라우저 `http://198.18.0.1:8080` 접속 → 720p@30fps 영상 출력 확인
   - [ ] 기어 P → D 변속 시 브라우저 영상 스트림 유지 확인
   - [ ] 지도 앱 탭·드래그·핀치 줌 반응성 및 내비 안내 음성 블루투스 출력 확인
   - [ ] 15분 이상 주행 중 SourceBuffer 메모리 증가 및 지연 누적 없음 확인
