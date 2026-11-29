package dev.sixik.tracy;

/**
 * Constants for the Tracy {@code v0.15.0} binary wire protocol ({@code ProtocolVersion = 83}).
 *
 * <p>All structs in the Tracy sources are declared inside {@code #pragma pack(push, 1)}, so there
 * is no alignment or padding: every field offset equals the sum of the sizes of preceding fields.
 * Byte order is little-endian (matching x86/ARM {@code memcpy} output and server reads).
 *
 * <p>References: {@code public/common/TracyProtocol.hpp}, {@code public/common/TracyQueue.hpp},
 * {@code public/client/TracyProfiler.cpp} ({@code Worker}, {@code Dequeue},
 * {@code HandleServerQuery}, {@code SendString}, {@code SendSourceLocation}).
 */
final class TracyProtocol {

    private TracyProtocol() {
    }

    // ---------------------------------------------------------------------------------------------
    // Handshake (TracyProtocol.hpp)
    // ---------------------------------------------------------------------------------------------

    /**
     * Protocol version sent by the server (GUI) right after the shibboleth; must match exactly.
     */
    static final int PROTOCOL_VERSION = 83;

    /**
     * Magic 8-byte string {@code "TracyPrf"} (no null terminator) sent by the GUI to start a connection.
     */
    static final byte[] HANDSHAKE_SHIBBOLETH = {'T', 'r', 'a', 'c', 'y', 'P', 'r', 'f'};

    /**
     * Response {@code HandshakeStatus::HandshakeWelcome} (uint8).
     */
    static final byte HANDSHAKE_WELCOME = 1;

    /**
     * Response {@code HandshakeStatus::HandshakeProtocolMismatch} (uint8).
     */
    static final byte HANDSHAKE_PROTOCOL_MISMATCH = 2;

    /**
     * Target (maximum) uncompressed size of a single LZ4 frame in bytes: {@code TargetFrameSize = 256 KiB}.
     */
    static final int TARGET_FRAME_SIZE = 256 * 1024;

    /**
     * Maximum compressed frame size: {@code Lz4CompressBound(TargetFrameSize)} = n + n/255 + 16 bytes.
     */
    static final int LZ4_SIZE = TARGET_FRAME_SIZE + TARGET_FRAME_SIZE / 255 + 16;

    // ---------------------------------------------------------------------------------------------
    // struct WelcomeMessage — 1170 bytes
    // ---------------------------------------------------------------------------------------------

    /**
     * Offset of {@code double timerMul} — multiplier converting ticks to nanoseconds.
     */
    static final int WM_TIMER_MUL = 0;
    /**
     * Offset of {@code int64 initBegin} — base timestamp (ticks) used by the server as timeline origin.
     */
    static final int WM_INIT_BEGIN = 8;
    /**
     * Offset of {@code int64 initEnd} — profiler initialization completion timestamp (ticks).
     */
    static final int WM_INIT_END = 16;
    /**
     * Offset of {@code uint64 resolution} — minimum observable timer step (ticks).
     */
    static final int WM_RESOLUTION = 24;
    /**
     * Offset of {@code uint64 epoch} — Unix start timestamp, seconds.
     */
    static final int WM_EPOCH = 32;
    /**
     * Offset of {@code uint64 exectime} — Unix modification timestamp of the executable, seconds.
     */
    static final int WM_EXECTIME = 40;
    /**
     * Offset of {@code uint64 pid}.
     */
    static final int WM_PID = 48;
    /**
     * Offset of {@code int64 samplingPeriod} (0 means sampling is disabled).
     */
    static final int WM_SAMPLING_PERIOD = 56;
    /**
     * Offset of {@code uint8 flags} ({@link #WELCOME_FLAG_ON_DEMAND}, etc.).
     */
    static final int WM_FLAGS = 64;
    /**
     * Offset of {@code uint8 cpuArch} ({@code CpuArchitecture}).
     */
    static final int WM_CPU_ARCH = 65;
    /**
     * Offset of {@code char cpuManufacturer[12]}.
     */
    static final int WM_CPU_MANUFACTURER = 66;
    /**
     * Offset of {@code uint32 cpuId}.
     */
    static final int WM_CPU_ID = 78;
    /**
     * Offset of {@code char programName[64]} (null-terminated, max 63 chars).
     */
    static final int WM_PROGRAM_NAME = 82;
    /**
     * Offset of {@code char hostInfo[1024]} (null-terminated, max 1023 chars).
     */
    static final int WM_HOST_INFO = 146;
    /**
     * {@code sizeof(WelcomeMessage)} = 146 + 1024.
     */
    static final int WELCOME_MESSAGE_SIZE = 1170;
    /**
     * {@code WelcomeMessageProgramNameSize}.
     */
    static final int PROGRAM_NAME_SIZE = 64;
    /**
     * {@code WelcomeMessageHostInfoSize}.
     */
    static final int HOST_INFO_SIZE = 1024;

    /**
     * {@code WelcomeFlag::OnDemand}: events are sent only while a GUI is connected; reconnections are allowed.
     */
    static final byte WELCOME_FLAG_ON_DEMAND = 1;

    /**
     * {@code CpuArchitecture}: Unknown / X86 / X64 / Arm32 / Arm64.
     */
    static final byte CPU_ARCH_UNKNOWN = 0, CPU_ARCH_X86 = 1, CPU_ARCH_X64 = 2, CPU_ARCH_ARM32 = 3, CPU_ARCH_ARM64 = 4;

    /**
     * {@code sizeof(OnDemandPayloadMessage)}: {@code uint64 frames} @0, {@code uint64 currentTime} @8.
     */
    static final int ON_DEMAND_PAYLOAD_SIZE = 16;

    // ---------------------------------------------------------------------------------------------
    // struct ServerQueryPacket — 13 bytes: uint8 type @0, uint64 ptr @1, uint32 extra @9
    // ---------------------------------------------------------------------------------------------

    /**
     * {@code ServerQueryPacketSize}.
     */
    static final int SERVER_QUERY_PACKET_SIZE = 13;

    /**
     * {@code enum ServerQuery : uint8_t} values.
     */
    static final int SQ_TERMINATE = 0, SQ_STRING = 1, SQ_THREAD_STRING = 2, SQ_SOURCE_LOCATION = 3,
            SQ_PLOT_NAME = 4, SQ_FRAME_NAME = 5, SQ_PARAMETER = 6, SQ_FIBER_NAME = 7, SQ_EXTERNAL_NAME = 8,
            SQ_DISCONNECT = 9, SQ_CALLSTACK_FRAME = 10, SQ_SYMBOL = 11, SQ_SYMBOL_CODE = 12,
            SQ_SOURCE_CODE = 13, SQ_DATA_TRANSFER = 14, SQ_DATA_TRANSFER_PART = 15;

    // ---------------------------------------------------------------------------------------------
    // enum class QueueType : uint8_t (used values only; indices match enum order)
    // ---------------------------------------------------------------------------------------------

    static final byte QT_ZONE_BEGIN = 19, QT_ZONE_BEGIN32 = 20, QT_ZONE_BEGIN16 = 21;
    static final byte QT_ZONE_END = 25, QT_ZONE_END32 = 26, QT_ZONE_END16 = 27;
    static final byte QT_PLOT_DATA_INT = 55, QT_PLOT_DATA_FLOAT = 56, QT_PLOT_DATA_DOUBLE = 57;
    static final byte QT_TERMINATE = 73, QT_KEEP_ALIVE = 74, QT_THREAD_CONTEXT = 75;
    static final byte QT_FRAME_MARK_MSG = 83, QT_SOURCE_LOCATION = 87, QT_PLOT_CONFIG = 106;
    static final byte QT_ACK_SERVER_QUERY_NOOP = 108, QT_ACK_SOURCE_CODE_NOT_AVAILABLE = 109,
            QT_ACK_SYMBOL_CODE_NOT_AVAILABLE = 110;
    static final byte QT_STRING_DATA = 119, QT_THREAD_NAME = 120, QT_PLOT_NAME = (byte) 121,
            QT_FRAME_NAME = (byte) 125, QT_FIBER_NAME = (byte) 131;
    static final byte QT_GPU_ZONE_BEGIN = 45, QT_GPU_ZONE_END = 49, QT_GPU_TIME = 60, QT_GPU_CONTEXT_NAME = 61,
            QT_GPU_TIME_SYNC = 77, QT_GPU_NEW_CONTEXT = 95;
    static final byte QT_SINGLE_STRING_DATA = 112, QT_SINGLE_STRING_DATA8 = 114;

    // ---------------------------------------------------------------------------------------------
    // Wire event sizes: QueueDataSize[type] = sizeof(QueueHeader)=1 + sizeof(payload)
    // ---------------------------------------------------------------------------------------------

    /**
     * ThreadContext: hdr + {@code uint32 thread}@1.
     */
    static final int SZ_THREAD_CONTEXT = 5;
    /**
     * ZoneBegin: hdr + {@code int64 time}@1 + {@code uint64 srcloc}@9.
     */
    static final int SZ_ZONE_BEGIN = 17;
    /**
     * ZoneBegin32: hdr + {@code uint32 time}@1 + {@code uint64 srcloc}@5.
     */
    static final int SZ_ZONE_BEGIN32 = 13;
    /**
     * ZoneBegin16: hdr + {@code uint16 time}@1 + {@code uint64 srcloc}@3.
     */
    static final int SZ_ZONE_BEGIN16 = 11;
    /**
     * ZoneEnd: hdr + {@code int64 time}@1.
     */
    static final int SZ_ZONE_END = 9;
    /**
     * ZoneEnd32: hdr + {@code uint32 time}@1.
     */
    static final int SZ_ZONE_END32 = 5;
    /**
     * ZoneEnd16: hdr + {@code uint16 time}@1.
     */
    static final int SZ_ZONE_END16 = 3;
    /**
     * PlotDataInt / PlotDataDouble: hdr + {@code uint64 name}@1 + {@code int64 time}@9 + {@code int64|double val}@17.
     */
    static final int SZ_PLOT_DATA_64 = 25;
    /**
     * PlotDataFloat: hdr + {@code uint64 name}@1 + {@code int64 time}@9 + {@code float val}@17.
     */
    static final int SZ_PLOT_DATA_FLOAT = 21;
    /**
     * FrameMarkMsg: hdr + {@code int64 time}@1 + {@code uint64 name}@9.
     */
    static final int SZ_FRAME_MARK = 17;
    /**
     * SourceLocation: hdr + {@code uint64 name}@1 + {@code uint64 function}@9 + {@code uint64 file}@17
     * + {@code uint32 line}@25 + {@code uint8 b}@29 + {@code uint8 g}@30 + {@code uint8 r}@31.
     */
    static final int SZ_SOURCE_LOCATION = 32;
    /**
     * PlotConfig: hdr + {@code uint64 name}@1 + {@code uint8 type}@9 + {@code uint8 step}@10 + {@code uint8 fill}@11 + {@code uint32 color}@12.
     */
    static final int SZ_PLOT_CONFIG = 16;
    /**
     * String transfer (StringData/ThreadName/PlotName/...): hdr + {@code uint64 ptr}@1; followed by {@code uint16 len} and payload bytes.
     */
    static final int SZ_STRING_TRANSFER = 9;
    /**
     * AckSourceCodeNotAvailable: hdr + {@code uint32 id}@1.
     */
    static final int SZ_ACK_SOURCE_CODE_NOT_AVAILABLE = 5;

    // ---- GPU (QueueGpu* in TracyQueue.hpp)

    /**
     * GpuNewContext: hdr + {@code int64 cpuTime}@1 (absolute) + {@code int64 gpuTime}@9 + {@code uint32 thread}@17
     * + {@code float period}@21 + {@code uint8 context}@25 + {@code uint8 flags}@26 + {@code uint8 type}@27.
     */
    static final int SZ_GPU_NEW_CONTEXT = 28;
    /**
     * GpuZoneBegin: hdr + {@code int64 cpuTime}@1 (delta from m_refTimeThread) + {@code uint32 thread}@9
     * + {@code uint16 queryId}@13 + {@code uint8 context}@15 + {@code uint64 srcloc}@16.
     */
    static final int SZ_GPU_ZONE_BEGIN = 24;
    /**
     * GpuZoneEnd: hdr + {@code int64 cpuTime}@1 (delta) + {@code uint32 thread}@9 + {@code uint16 queryId}@13 + {@code uint8 context}@15.
     */
    static final int SZ_GPU_ZONE_END = 16;
    /**
     * GpuTime: hdr + {@code int64 gpuTime}@1 (delta from m_refTimeGpu, shared across all contexts) + {@code uint16 queryId}@9 + {@code uint8 context}@11.
     */
    static final int SZ_GPU_TIME = 12;
    /**
     * GpuTimeSync: hdr + {@code int64 gpuTime}@1 + {@code int64 cpuTime}@9 (both absolute) + {@code uint8 context}@17.
     */
    static final int SZ_GPU_TIME_SYNC = 18;
    /**
     * GpuContextName: hdr + {@code uint8 context}@1; preceded by a SingleStringData(8) carrying the name.
     */
    static final int SZ_GPU_CONTEXT_NAME = 2;

    /**
     * {@code GpuContextType}: valid values 1..10 (0 = Invalid, rejected by the server).
     */
    static final int GPU_CONTEXT_TYPE_MAX = 10;

    // ---- Messages, zone extras, named frames.

    /**
     * QueueType codes. {@code ZoneText}/{@code ZoneName}/{@code Message*}/{@code MessageAppInfo} are preceded by a
     * SingleStringData(8) carrying the text; {@code MessageLiteral*} reference a string by pointer (server issues
     * {@code ServerQueryString}).
     */
    static final byte QT_ZONE_TEXT = 0, QT_ZONE_NAME = 1, QT_MESSAGE = 2, QT_MESSAGE_COLOR = 3, QT_MESSAGE_APP_INFO = 6;
    static final byte QT_ZONE_COLOR = 81, QT_ZONE_VALUE = 82, QT_FRAME_MARK_MSG_START = 84, QT_FRAME_MARK_MSG_END = 85;
    static final byte QT_MESSAGE_LITERAL = 91, QT_MESSAGE_LITERAL_COLOR = 92;

    /**
     * ZoneText / ZoneName: hdr only (text arrives in the preceding SingleStringData).
     */
    static final int SZ_ZONE_TEXT = 1;
    /**
     * ZoneColor: hdr + {@code uint8 b}@1, {@code g}@2, {@code r}@3.
     */
    static final int SZ_ZONE_COLOR = 4;
    /**
     * ZoneValue: hdr + {@code uint64 value}@1.
     */
    static final int SZ_ZONE_VALUE = 9;
    /**
     * Message: hdr + {@code int64 time}@1 (absolute) + {@code uint8 metadata}@9.
     * <p>The client keeps {@code QueueMessageFat} in its queue and sends only the first 10 bytes: the low byte of the
     * little-endian {@code TaggedUserlandAddress} is exactly the metadata tag.
     */
    static final int SZ_MESSAGE = 10;
    /**
     * MessageColor: hdr + {@code int64 time}@1 + {@code b}@9, {@code g}@10, {@code r}@11 + {@code uint8 metadata}@12.
     */
    static final int SZ_MESSAGE_COLOR = 13;
    /**
     * MessageAppInfo: hdr + {@code int64 time}@1 (absolute).
     */
    static final int SZ_MESSAGE_APP_INFO = 9;
    /**
     * MessageLiteral: hdr + {@code int64 time}@1 + {@code uint64 textAndMetadata}@9 = {@code (ptr << 8) | metadata}.
     */
    static final int SZ_MESSAGE_LITERAL = 17;
    /**
     * MessageLiteralColor: hdr + {@code int64 time}@1 + {@code b g r}@9..11 + {@code uint64 textAndMetadata}@12.
     */
    static final int SZ_MESSAGE_LITERAL_COLOR = 20;

    /**
     * {@code MessageSourceType::User}; metadata = {@code severity << 4 | source}.
     */
    static final int MESSAGE_SOURCE_USER = 0;

    // ---- UDP discovery broadcast (BroadcastMessage, BroadcastVersion 3).

    /**
     * {@code BroadcastVersion}.
     */
    static final short BROADCAST_VERSION = 3;
    /**
     * Offsets in {@code BroadcastMessage}: {@code uint16 broadcastVersion}@0, {@code uint16 listenPort}@2,
     * {@code uint32 protocolVersion}@4, {@code uint64 pid}@8, {@code int32 activeTime}@16 (seconds since start,
     * -1 = "client is busy/gone"), {@code char programName[64]}@20. Sent length = 20 + strlen(programName) + 1.
     */
    static final int BC_VERSION = 0, BC_LISTEN_PORT = 2, BC_PROTOCOL = 4, BC_PID = 8, BC_ACTIVE_TIME = 16, BC_PROGRAM_NAME = 20;
    /**
     * Default UDP port the GUI listens on for broadcasts ({@code TRACY_BROADCAST_PORT}, independent of the data port).
     */
    static final int BROADCAST_PORT = 8086;
    /**
     * Interval between broadcasts while waiting for a connection, ns (3 s, as in {@code Profiler::Worker}).
     */
    static final long BROADCAST_INTERVAL_NS = 3_000_000_000L;

    /**
     * {@code ProtocolOffset16Bit = 1 << 16}: delta time bias for the 32-bit event encoding.
     */
    static final long PROTOCOL_OFFSET_16 = 1L << 16;
    /**
     * {@code ProtocolOffset32Bit = (1 << 16) + (1 << 32)}: delta time bias for non-negative 64-bit events.
     */
    static final long PROTOCOL_OFFSET_32 = (1L << 16) + (1L << 32);
}
