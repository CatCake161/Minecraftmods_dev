package com.example.cinema.client.media.audio.playback;

import com.example.cinema.CinemaLog;
import com.example.cinema.client.media.AvReceiverPlaybackManager;
import com.example.cinema.client.media.audio.AcousticScale;
import com.example.cinema.client.media.audio.acoustics.propagation.AirAbsorption;
import com.example.cinema.client.media.audio.AudioChunk;
import com.example.cinema.client.media.audio.dsp.Biquad;
import com.example.cinema.client.media.audio.dsp.FirBackend;
import com.example.cinema.client.media.audio.dsp.MinimumPhaseFir;
import com.example.cinema.client.media.audio.reflection.LateReflectionBus;
import com.example.cinema.client.media.audio.reflection.LateReflectionSettings;
import com.example.cinema.client.media.audio.rir.RirDirectPath;
import com.example.cinema.client.media.audio.rir.LateRirPath;
import com.example.cinema.client.media.audio.rir.LateTailProfile;
import com.example.cinema.client.media.audio.rir.LegacyTapBaker;
import com.example.cinema.client.media.audio.rir.LowFrequencyPath;
import com.example.cinema.client.media.audio.rir.LowRirSet;
import com.example.cinema.client.media.audio.rir.Lr4Crossover;
import com.example.cinema.client.media.audio.rir.SpatialRir;
import org.lwjgl.BufferUtils;
import org.lwjgl.openal.AL;
import org.lwjgl.openal.AL10;
import org.lwjgl.openal.ALC;
import org.lwjgl.openal.ALC10;
import org.lwjgl.openal.ALC11;
import org.lwjgl.openal.ALCapabilities;
import org.lwjgl.openal.ALCCapabilities;
import org.lwjgl.openal.EXTFloat32;
import org.lwjgl.openal.EXTThreadLocalContext;
import org.lwjgl.openal.SOFTDeviceClock;
import org.lwjgl.openal.SOFTSourceLatency;
import org.lwjgl.openal.SOFTSourceStartDelay;

import java.nio.DoubleBuffer;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.nio.ShortBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.lwjgl.openal.AL10.*;
import static org.lwjgl.system.MemoryUtil.NULL;

/**
 * Six independent mono OpenAL sources in one cinema-owned context.
 *
 * <p>Each AV receiver playback proxy owns one engine/context, so multiple
 * receivers can play independently. The decoder submits interleaved 5.1 chunks.
 * The audio thread deinterleaves each chunk, queues one mono buffer per speaker,
 * and schedules all six sources at the same device-clock instant. It also runs
 * the first-order reflection pool and the geometric late-reflection bus
 * (six fixed wet sources, including LFE), then publishes the audible media clock
 * so the render thread can choose video frames without touching OpenAL.
 */
public final class CinemaAudioEngine implements AutoCloseable {
	public static final int SAMPLE_RATE = 48_000;
	/** LR4 crossover between the R3 low path and the R1/R2 high path. */
	public static final double R3_CROSSOVER_HZ = 521.0;
	public static final int CHANNELS = 6;
	/** Enable the continuous-RIR direct path; defaults on. */
	public static final String RIR_PROPERTY = "cinema.audio.rir";
	/** Fold the late field onto physical speakers; defaults on. */
	public static final String LATE_RIR_PROPERTY = "cinema.audio.lateRir";
	public static final String R3_LOW_PROPERTY = "cinema.audio.r3low";
	private static volatile boolean rirEngineEnabled =
		Boolean.parseBoolean(System.getProperty(RIR_PROPERTY, "true"));
	private static volatile boolean lateRirEnabled =
		Boolean.parseBoolean(System.getProperty(LATE_RIR_PROPERTY, "true"));
	private static volatile boolean r3LowEnabled =
		Boolean.parseBoolean(System.getProperty(R3_LOW_PROPERTY, "true"));

	public static boolean rirEngineEnabled() {
		return rirEngineEnabled;
	}

	/** Runtime toggle for the in-game debug command; applies on the next block. */
	public static void setRirEngineEnabled(boolean enabled) {
		rirEngineEnabled = enabled;
		if (enabled) {
			for (CinemaAudioEngine engine : OPEN_ENGINES) {
				engine.publishCurrentRirDirect();
			}
		}
	}

	public static boolean lateRirEnabled() {
		return lateRirEnabled;
	}

	public static void setLateRirEnabled(boolean enabled) {
		lateRirEnabled = enabled;
		if (enabled) {
			for (CinemaAudioEngine engine : OPEN_ENGINES) {
				engine.prepareLateRirPathIfEnabled();
			}
		}
	}

	public static boolean r3LowEnabled() {
		return r3LowEnabled;
	}

	public static void setR3LowEnabled(boolean enabled) {
		r3LowEnabled = enabled;
	}
	/**
	 * Direct sources present in the default virtual 5.1 layout. The actual
	 * count is dynamic and may be larger when one channel drives several
	 * physical speakers; see {@link #directSourceCount()} and
	 * {@link #setChannelLayout(int[], float[][], float[], MinimumPhaseFir[],
	 * float[], float[], float[])}.
	 */
	private static final int DEFAULT_DIRECT_SOURCES = CHANNELS;
	private static final int BUFFER_COUNT = 4;
	/** Small queue blocks keep FIR updates within ~170 ms of playback. */
	private static final int BLOCK_FRAMES = 2_048;
	private static final float BASE_GAIN = 0.65f;
	/**
	 * Fixed gain between the receiver master volume and the per-source gain.
	 * Exposed read-only so offline measurement tools can reproduce the engine's
	 * unity-volume operating point without duplicating the value.
	 */
	public static final float OUTPUT_BASE_GAIN = BASE_GAIN;
	/** Receiver master-volume ceiling: +18 dB. */
	private static final float MAX_MASTER_GAIN =
		(float) Math.pow(10.0, 18.0 / 20.0);
	/** Per-source channel-gain ceiling: +12 dB. */
	private static final float MAX_CHANNEL_SOURCE_GAIN =
		(float) Math.pow(10.0, 12.0 / 20.0);
	/** Time constant for smoothing listener-relative source positions. */
	private static final double POSITION_SMOOTHING_SECONDS = 0.03;
	/** Time constant for smoothing occlusion-driven source gain changes. */
	private static final double GAIN_SMOOTHING_SECONDS = 0.03;
	/**
	 * Wet output points: physical speakers plus reflection ghost speakers. The
	 * late bus input is still the six 5.1 source channels.
	 */
	private static final int WET_SOURCES = LateReflectionBus.MAX_OUTPUT_CHANNELS;
	public static final int MAX_WET_SOURCES = WET_SOURCES;
	public static final double LATE_RIR_FRAMES_SECONDS = 2.50;
	/**
	 * Hard per-engine OpenAL source budget. Real speaker sources are reserved
	 * first, the wet point pool is part of the reservation, and the remainder
	 * is the reflection pool. With 5.1 and one speaker per channel this is
	 * 6 direct + 24 wet + 98 reflection = 128. If a channel drives multiple
	 * speakers, direct sources grow and the reflection pool shrinks.
	 *
	 * <p>Future channel expansion must keep this partition: direct speaker
	 * sources, then dynamically managed first-order reflections, premium
	 * second/third-order taps and the lazy wet bus. Do not raise the total
	 * beyond {@link #MAX_SOURCES} without revisiting the limiter peak budget.
	 */
	public static final int MAX_SOURCES = 128;
	/**
	 * Maximum direct sources reserved for physically linked speakers. A single
	 * 5.1 channel may drive several speakers, so direct sources are counted per
	 * speaker, not per channel. Direct sources always win the 128-source budget;
	 * the reflection pool is whatever remains after direct and wet sources.
	 */
	public static final int MAX_DIRECT_SOURCES = 64;
	/**
	 * Maximum reflection-source slots. The actual pool is
	 * {@link #reflectionSourcesFor(int)} of the direct count and whether the
	 * wet point pool is allocated: 116 slots while late reverb is off, 98 while
	 * the 24-point wet pool is active on a 5.1 layout.
	 */
	public static final int MAX_REFLECTION_SOURCES = 116;

	/**
	 * Reflection sources left after reserving one direct source per linked
	 * physical speaker and the 24-point wet pool.
	 */
	public static int reflectionSourcesFor(int directSources) {
		int direct = Math.max(0, Math.min(MAX_DIRECT_SOURCES, directSources));
		return Math.max(0, Math.min(MAX_REFLECTION_SOURCES,
			MAX_SOURCES - direct - WET_SOURCES));
	}
	/**
	 * OpenAL defaults AL_MAX_GAIN to 1.0. The extended receiver range and the
	 * reflection trim can exceed that, so every source raises its own ceiling.
	 */
	private static final float MAX_SOURCE_GAIN = 64.0f;
	/**
	 * Raw per-channel history for per-tap reflections and direct propagation
	 * delay. 262144 frames is ~5.46 s; the block-sized guard leaves ~5.42 s of
	 * safe delay. This is a memory capacity, not an RT60 or geometric hard cap.
	 */
	private static final int RAW_HISTORY_FRAMES = 262_144;
	private static final int RAW_HISTORY_MASK = RAW_HISTORY_FRAMES - 1;
	/** Order-2/3/4 geometric late bus: ~5.46 s history and 1024 taps. */
	private static final int LATE_BUS_HISTORY_FRAMES = 262_144;
	/**
	 * Maximum taps the geometric late bus renders. 1024 matches the raised
	 * RT candidate budget; the audio-thread cost is linear in the tap count, so
	 * 512 -> 1024 doubles it until the DSP taps move to CUDA.
	 */
	public static final int LATE_BUS_MAX_TAPS = 1_024;
	/** Dedicated LFE wet send low-pass; keeps mid/high out of the subwoofer. */
	private static final double WET_LFE_LOWPASS_HZ = 120.0;
	/** 30 ms fade-in/out for reflection tap appearance and disappearance. */
	private static final int REFLECTION_FADE_FRAMES = 1_440;
	/** Delay changes glide instead of jumping when the listener moves. */
	private static final double REFLECTION_DELAY_SMOOTHING_SECONDS = 0.15;
	private static final String[] LABELS = {"FL", "FR", "FC", "LFE", "BL", "BR"};
	private static final Set<CinemaAudioEngine> OPEN_ENGINES = ConcurrentHashMap.newKeySet();
	/** Last queried per-context OpenAL source limit; -1 until an engine opens. */
	private static volatile int openAlMonoSources = -1;
	private static volatile int openAlStereoSources = -1;

	static {
		Runtime.getRuntime().addShutdownHook(new Thread(() -> {
			for (CinemaAudioEngine engine : OPEN_ENGINES.toArray(new CinemaAudioEngine[0])) {
				engine.close();
			}
		}, "cinema-audio-shutdown"));
	}

	private static final float[][] DEFAULT_POSITIONS = {
		{-3.0f, 0.0f, -4.0f},
		{3.0f, 0.0f, -4.0f},
		{0.0f, 0.0f, -4.5f},
		{0.0f, 0.0f, -2.5f},
		{-3.0f, 0.0f, 3.0f},
		{3.0f, 0.0f, 3.0f},
	};
	private static final float[] DEFAULT_WET_POSITION = {0.0f, 0.0f, -1.0f};

	/**
	 * One active OpenAL source snapshot for the debug overlay. Positions are
	 * listener-relative, matching {@link #setChannelLayout}.
	 */
	public record DebugSource(String key, int channel, int order,
							  boolean direct, float[] position, float gain) {
	}

	private final BlockingQueue<AudioChunk> input = new ArrayBlockingQueue<>(32);
	private final Deque<ChunkMeta> masterQueue = new ArrayDeque<>();
	private final AtomicBoolean running = new AtomicBoolean(true);
	private final AtomicBoolean closeStarted = new AtomicBoolean();
	private final Thread thread;
	private final java.util.concurrent.atomic.AtomicBoolean threadStarted = new java.util.concurrent.atomic.AtomicBoolean();
	private final ResetQueue resetQueue = new ResetQueue();
	private volatile boolean rirResetRequested;
	private volatile double resetStartPts;

	@SuppressWarnings("unchecked")
	private final Deque<Integer>[] freeBuffers = new Deque[MAX_DIRECT_SOURCES];
	private final int[] sources = new int[MAX_DIRECT_SOURCES];
	private final int[][] buffers = new int[MAX_DIRECT_SOURCES][BUFFER_COUNT];
	private final ShortBuffer[] monoShortBuffers = new ShortBuffer[MAX_DIRECT_SOURCES];
	private final FloatBuffer[] monoFloatBuffers = new FloatBuffer[MAX_DIRECT_SOURCES];
	private int directSourceCount = DEFAULT_DIRECT_SOURCES;
	private final int[] wetSources = new int[WET_SOURCES];
	private final int[][] wetBuffers = new int[WET_SOURCES][BUFFER_COUNT];
	@SuppressWarnings("unchecked")
	private final Deque<Integer>[] wetFreeBuffers = new Deque[WET_SOURCES];
	private boolean wetSourcesAllocated;
	/** Audio-thread copy of the published wet point count. */
	private int wetPointCount;
	/** Audio-thread copy of the published wet point positions. */
	private float[][] wetPointPositions = new float[0][];
	/** Geometric order-2/3/4 late path. Audio-thread only. */
	private final LateReflectionBus lateBus = new LateReflectionBus(SAMPLE_RATE,
		LATE_BUS_HISTORY_FRAMES, LATE_BUS_MAX_TAPS, 0.030);
	private final float[][] lateBusInput =
		new float[LateReflectionBus.CHANNELS][BLOCK_FRAMES];
	private final float[][] lateBusOutput =
		new float[LateReflectionBus.MAX_OUTPUT_CHANNELS][BLOCK_FRAMES];
	/**
	 * Immutable late-tap snapshot. One volatile reference publishes the tap
	 * list together with the playback acceptance limits, so the audio thread
	 * never applies taps from one update with the limits of another.
	 */
	private volatile TapState lateTaps = TapState.EMPTY;
	private volatile List<DebugSource> debugSources = List.of();
	private long lastDebugSourceMillis;
	/** Immutable wet-output layout snapshot published by the client thread. */
	private volatile WetState wetLayout = WetState.EMPTY;
	private final AtomicInteger wetLayoutVersion = new AtomicInteger();
	private int appliedWetLayoutVersion = -1;
	private int[] wetLfeIndices = new int[0];
	private final boolean[] wetLfeMask = new boolean[MAX_WET_SOURCES];
	private final double[] wetLfeState1 = new double[MAX_WET_SOURCES];
	private final double[] wetLfeState2 = new double[MAX_WET_SOURCES];
	private final Biquad wetLfeFilter = Biquad.lowPass(WET_LFE_LOWPASS_HZ,
		Biquad.DEFAULT_Q, SAMPLE_RATE);
	private final float[] wetLfeScratch = new float[BLOCK_FRAMES];
	private final double[] lateLfeState1 = new double[MAX_DIRECT_SOURCES];
	private final double[] lateLfeState2 = new double[MAX_DIRECT_SOURCES];
	private final float[] lateLfeScratch = new float[BLOCK_FRAMES];
	private final AtomicInteger lateReflectionVersion = new AtomicInteger();
	private int appliedLateReflectionVersion = -1;
	private volatile LateReflectionSettings lateSettings = LateReflectionSettings.OFF;
	private final AtomicInteger lateSettingsVersion = new AtomicInteger();
	private int appliedLateSettingsVersion = -1;
	private float wetTrimGain;
	private float appliedWetGain = Float.NaN;
	/** Unified-matrix trim; the bake is calibrated, so default is unity. */
	private float appliedLateMatrixGain = 1.0f;

	/**
	 * Linear trim for the unified late matrix. Kept separate from the legacy
	 * discrete-bus {@code wetGainDb}; a value of 0 dB means the bake's own
	 * level is used unchanged.
	 */
	static float lateMatrixTrim(double trimDb) {
		double value = Math.pow(10.0,
			(Math.max(LateReflectionSettings.MIN_LATE_MATRIX_GAIN_DB,
				Math.min(LateReflectionSettings.MAX_LATE_MATRIX_GAIN_DB,
					trimDb))) / 20.0);
		return Float.isFinite((float) value) ? (float) value : 0.0f;
	}

	/**
	 * Absolute playback gain of the matrix before the direct-source AL_GAIN.
	 * The matrix bake already carries path, speaker and reflection levels, so
	 * this is just the engine base gain times the matrix trim.
	 */
	static float lateMatrixAbsoluteGain(float matrixTrim) {
		if (!(matrixTrim > 0.0f) || !Float.isFinite(matrixTrim)) {
			return 0.0f;
		}
		return OUTPUT_BASE_GAIN * matrixTrim;
	}

	/**
	 * Split the matrix absolute gain across the direct-source AL_GAIN. The
	 * direct source multiplies the whole mixed buffer by {@code directTarget},
	 * so this factor restores exactly {@code absoluteGain} for the late part.
	 *
	 * @return multiplier for the late samples, or 0 when the direct path is
	 *         silent
	 */
	static float lateMatrixMixScale(float directTarget, float absoluteGain) {
		if (!(directTarget > 1.0e-6f) || !Float.isFinite(directTarget)
			|| !(absoluteGain > 0.0f) || !Float.isFinite(absoluteGain)) {
			return 0.0f;
		}
		return absoluteGain / directTarget;
	}	private int appliedWetPointCount = -1;
	private boolean float32Buffers;
	private final DoubleBuffer latencyQuery = BufferUtils.createDoubleBuffer(2);

	private AudioChunk pendingChunk;
	private int pendingFrameOffset;
	private volatile boolean startRequested;
	private volatile boolean started;
	private volatile boolean paused;
	private boolean appliedPaused;
	private volatile float masterGain = 1.0f;
	private volatile boolean masterMuted;
	private final float[][] directPeakHistory = new float[MAX_DIRECT_SOURCES][BUFFER_COUNT];
	private int directPeakIndex;
	private final float[][] wetPeakHistory = new float[WET_SOURCES][BUFFER_COUNT];
	private int wetPeakIndex;
	/**
	 * Immutable direct-source layout snapshot published by the client thread.
	 * Replacing this one reference publishes channels, positions, gains,
	 * filters, occlusion/late sends and delays atomically, so the audio thread
	 * never mixes fields from two different layout updates.
	 */
	private volatile DirectLayout directLayout = DirectLayout.EMPTY;
	/** Last layout snapshot applied by the audio thread; audio-thread only. */
	private DirectLayout appliedLayout = DirectLayout.EMPTY;
	private final float[] predictedPeaks = new float[CHANNELS];
	private final float[] directTargets = new float[MAX_DIRECT_SOURCES];
	private float wetNextTarget;
	private volatile float limiterGain = 1.0f;
	private volatile boolean limiterEnabled = true;
	private volatile float limiterCeilingDb = OutputLimiter.CEILING_DB;
	private volatile double limiterReleaseSeconds = OutputLimiter.RELEASE_SECONDS;
	private float appliedLimiterGain = Float.NaN;
	private final AtomicInteger layoutVersion = new AtomicInteger();
	private final float[][] renderedPositions = defaultRenderedPositions();
	private final double[] slerpScratch = new double[3];
	private long lastPositionUpdateNanos;
	private double appliedMetersPerBlock = Double.NaN;
	private final FirBackend firBackend;
	private volatile RirDirectPath rirDirectPath;
	private volatile LateRirPath lateRirPath;
	private volatile LateReflectionBus.PreparedTaps preparedLateBusTaps;
	private volatile LateRirPath.PreparedRequest preparedLateRequest;
	private final float[][] lateRirOutput =
		new float[LateReflectionBus.MAX_OUTPUT_CHANNELS][BLOCK_FRAMES];
	private volatile LowFrequencyPath lowFrequencyPath;
	private volatile float r3LowGain = 1.0f;
	/** No-low band-level calibration; independent from the user low trim. */
	private volatile float lowCalibrationGain = 1.0f;
	private Lr4Crossover directCrossover;
	private Lr4Crossover lateCrossover;
	private Lr4Crossover lowPathCrossover;
	private float[][] directMatrix;
	private float[][] directHigh;
	private float[][] directLowScratch;
	private float[][] lowFiltered;
	private float[][] lowDiscard;
	private float[][] lateMatrix;
	private float[][] lateHigh;
	private float[][] lateLowScratch;
	private float[][] lowInput;
	private float[][] lowOutput;
	private float[] r3Silence;
	private final float[][] r3DirectMatrix =
		new float[MAX_DIRECT_SOURCES][BLOCK_FRAMES];
	private final float[][] r3DirectHigh =
		new float[MAX_DIRECT_SOURCES][BLOCK_FRAMES];
	private final float[][] r3DirectLowScratch =
		new float[MAX_DIRECT_SOURCES][BLOCK_FRAMES];
	private final float[][] r3LowFiltered =
		new float[MAX_DIRECT_SOURCES][BLOCK_FRAMES];
	private final float[][] r3LowDiscard =
		new float[MAX_DIRECT_SOURCES][BLOCK_FRAMES];
	private final float[][] r3LateMatrix =
		new float[MAX_DIRECT_SOURCES][BLOCK_FRAMES];
	private final float[][] r3LateHigh =
		new float[MAX_DIRECT_SOURCES][BLOCK_FRAMES];
	private final float[][] r3LateLowScratch =
		new float[MAX_DIRECT_SOURCES][BLOCK_FRAMES];
	private final float[][] r3LowInput =
		new float[MAX_DIRECT_SOURCES][BLOCK_FRAMES];
	private final float[][] r3LowOutput =
		new float[MAX_DIRECT_SOURCES][BLOCK_FRAMES];
	private final float[] r3SilenceScratch = new float[BLOCK_FRAMES];
	private final Lr4Crossover[] r3DirectCrossovers =
		new Lr4Crossover[MAX_DIRECT_SOURCES + 1];
	private final Lr4Crossover[] r3LateCrossovers =
		new Lr4Crossover[MAX_DIRECT_SOURCES + 1];
	private final Lr4Crossover[] r3LowCrossovers =
		new Lr4Crossover[MAX_DIRECT_SOURCES + 1];
	private int r3PathChannels = -1;
	private final float[][] rirDirectInput =
		new float[MAX_DIRECT_SOURCES][BLOCK_FRAMES];
	private final float[][] rirDirectOutput =
		new float[MAX_DIRECT_SOURCES][BLOCK_FRAMES];
	/** Smoothed/current and target direct delay in frames (audio thread only). */
	private final double[] directDelayFrames = new double[MAX_DIRECT_SOURCES];
	private final double[] directTargetDelayFrames = new double[MAX_DIRECT_SOURCES];
	private final float[] directInputScratch = new float[BLOCK_FRAMES];
	private final float[][] directOutputScratch =
		new float[MAX_DIRECT_SOURCES][BLOCK_FRAMES];
	private final float[] appliedGains = new float[MAX_DIRECT_SOURCES];
	private final float[] renderedChannelGains = defaultMaxGains();
	private final float[] renderedDistanceGains = defaultMaxGains();
	private final float[] renderedLateSendGains = defaultMaxGains();
	private final float[] renderedOcclusionGains = defaultMaxGains();
	private int appliedLayoutVersion = -1;
	private boolean appliedRirEnabled = rirEngineEnabled;
	private boolean appliedLateRirEnabled = lateRirEnabled;
	private long lastGainUpdateNanos;
	private final ReflectionSlot[] reflectionSlots =
		new ReflectionSlot[MAX_REFLECTION_SOURCES];
	private int reflectionSourceBudget = MAX_REFLECTION_SOURCES;
	private final float[][] rawHistory = new float[CHANNELS][RAW_HISTORY_FRAMES];
	private final float[] reflectionInputScratch = new float[BLOCK_FRAMES];
	private final float[] silenceScratch = new float[BLOCK_FRAMES];
	private final IntBuffer reflectionReclaimScratch =
		BufferUtils.createIntBuffer(BUFFER_COUNT);
	private final IntBuffer directReclaimScratch =
		BufferUtils.createIntBuffer(BUFFER_COUNT);
	private final Set<String> reflectionSeenKeys = new HashSet<>();
	private FloatBuffer reflectionFloatScratch;
	private ShortBuffer reflectionShortScratch;
	private long rawHistoryWriteFrame = Long.MIN_VALUE;
	private volatile ReflectionSource[] reflectionTargets = new ReflectionSource[0];
	private final AtomicInteger reflectionVersion = new AtomicInteger();
	private int appliedReflectionVersion = -1;
	private volatile double audiblePts;
	private volatile double latencySeconds;
	private volatile double lateDspNanos;
	private volatile long scheduledStartSystemNanos;
	private double lastEndPts;
	private ALCapabilities previousProcessCaps;
	private boolean threadLocalContext;
	private long deviceHandle = NULL;
	private long contextHandle = NULL;
	private long previousGlobalContext = NULL;
	private boolean ownsDevice;
	private OpenAlDevicePlan openAlPlan = OpenAlDevicePlan.NONE;
	private OpenAlDeviceSnapshot failedOpenAlSnapshot;
	private boolean firBackendPrewarmed;

	public CinemaAudioEngine() {
		this(FirBackend.create(
			MAX_DIRECT_SOURCES + MAX_REFLECTION_SOURCES, BLOCK_FRAMES, 4096));
	}

	/**
	 * Test seam: injects the FIR backend so backend lifetime can be asserted
	 * without an OpenAL device. Production code uses the public constructor.
	 */
	CinemaAudioEngine(FirBackend firBackend) {
		this.firBackend = firBackend;
		for (int count = 1; count <= MAX_DIRECT_SOURCES; count++) {
			r3DirectCrossovers[count] = new Lr4Crossover(count, SAMPLE_RATE,
				R3_CROSSOVER_HZ);
			r3LateCrossovers[count] = new Lr4Crossover(count, SAMPLE_RATE,
				R3_CROSSOVER_HZ);
			r3LowCrossovers[count] = new Lr4Crossover(count, SAMPLE_RATE,
				R3_CROSSOVER_HZ);
		}
		for (int i = 0; i < MAX_DIRECT_SOURCES; i++) {
			freeBuffers[i] = new ArrayDeque<>(BUFFER_COUNT);
			appliedGains[i] = Float.NaN;
		}
		for (int i = 0; i < WET_SOURCES; i++) {
			wetFreeBuffers[i] = new ArrayDeque<>(BUFFER_COUNT);
		}
		thread = new Thread(this::run, "cinema-audio");
		thread.setDaemon(true);
		OPEN_ENGINES.add(this);
	}

	public void start() {
		if (threadStarted.compareAndSet(false, true)) {
			thread.start();
		}
	}

	/** Stops all current sources and prepares the same device/context for a new file. */
	public void reset() {
		reset(0.0);
	}

	/** Flushes queued audio and resets the media clock to {@code startPts}. */
	public void reset(double startPts) {
		reset(startPts, true);
	}

	/**
	 * Lightweight seek flush: stops/un-queues sources and resets the clock, but
	 * keeps the existing OpenAL sources and buffers allocated.
	 */
	public void flush(double startPts) {
		reset(startPts, false);
	}

	private void reset(double startPts, boolean fullReset) {
		if (!running.get()) {
			return;
		}
		double safeStart = ResetQueue.normalizeStartPts(startPts);
		if (!threadStarted.get()) {
			resetStartPts = safeStart;
			clearQueues();
			audiblePts = safeStart;
			lastEndPts = safeStart;
			latencySeconds = 0.0;
			return;
		}
		if (!thread.isAlive()) {
			return;
		}
		ResetQueue.Request request = resetQueue.enqueue(safeStart, fullReset);
		try {
			request.done().await(1, TimeUnit.SECONDS);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	public void submit(AudioChunk chunk) throws InterruptedException {
		while (running.get()) {
			if (input.offer(chunk, 100, TimeUnit.MILLISECONDS)) {
				return;
			}
		}
	}

	/** Drops queued decoder output; used to unblock a decoder being cancelled. */
	public void clearInput() {
		input.clear();
	}

	public void startPlayback() {
		startRequested = true;
	}

	public boolean isStarted() {
		return started;
	}

	public double audiblePtsSeconds() {
		return audiblePts;
	}

	public double latencySeconds() {
		return latencySeconds;
	}

	/** Current output-limiter gain reduction in dB, or {@code 0} when idle. */
	public float limiterReductionDb() {
		return OutputLimiter.reductionDb(limiterGain);
	}

	/**
	 * Configurable limiter bypass/ceiling/release. All values are read by the
	 * audio thread on every gain update, so changes apply without restarting
	 * playback. Out-of-range inputs fall back to the limiter defaults.
	 */
	public void setLimiterSettings(boolean enabled, float ceilingDb,
								   double releaseSeconds) {
		limiterEnabled = enabled;
		setLimiterSettings(ceilingDb, releaseSeconds);
	}

	public void setLimiterSettings(float ceilingDb, double releaseSeconds) {
		limiterCeilingDb = Float.isFinite(ceilingDb) && ceilingDb <= 0.0f
			? ceilingDb : OutputLimiter.CEILING_DB;
		limiterReleaseSeconds =
			Double.isFinite(releaseSeconds) && releaseSeconds > 0.0
				? releaseSeconds : OutputLimiter.RELEASE_SECONDS;
	}

	/**
	 * Wall-clock timestamp of the scheduled six-source start, or 0 before the
	 * first start. Used to align the first video frame with the first audio.
	 */
	public long scheduledStartSystemNanos() {
		return scheduledStartSystemNanos;
	}

	public void setPaused(boolean value) {
		paused = value;
	}

	/**
	 * Receiver volume as linear amplitude, on top of the fixed source gain.
	 * The receiver allows up to +18 dB (linear 7.94); the output limiter keeps
	 * the final mix below its ceiling instead of hard-clipping.
	 */
	public void setMasterGain(float volume, boolean muted) {
		masterGain = Float.isFinite(volume)
			? Math.max(0.0f, Math.min(MAX_MASTER_GAIN, volume)) : 0.0f;
		masterMuted = muted;
	}

	/** Receiver volume currently applied by the mixer, as linear amplitude. */
	public float masterGainLinear() {
		return masterGain;
	}

	/** Whether the mixer is currently muted by the receiver. */
	public boolean masterMuted() {
		return masterMuted;
	}

	/**
	 * Updates the six mono source positions (listener-relative: x right, y up,
	 * z forward is negative), per-channel linear gains, combined direct FIRs
	 * and broadband occlusion gains. Null entries keep the default virtual 5.1
	 * layout for that channel. Channel gain is capped at +12 dB to match the
	 * receiver's level limit.
	 *
	 * <p>Distance attenuation is computed here from the smoothed source radius;
	 * the direct FIR already carries on-axis/directivity, air absorption and
	 * the occlusion low-pass shape. The occlusion gain is smoothed before it
	 * reaches AL_GAIN so a newly blocked path does not click.
	 */
	public void setChannelLayout(float[][] positions, float[] gains) {
		setChannelLayout(positions, gains, null, null);
	}

	public void setChannelLayout(float[][] positions, float[] gains,
								 MinimumPhaseFir[] filters) {
		setChannelLayout(positions, gains, filters, null);
	}

	public void setChannelLayout(float[][] positions, float[] gains,
								 MinimumPhaseFir[] filters,
								 float[] occlusionGains) {
		setChannelLayout(positions, gains, filters, occlusionGains, null);
	}

	/**
	 * Backward-compatible identity mapping for the default one-source-per-channel
	 * layout. Prefer the overload that also supplies {@code sourceChannels} for
	 * multiple physical speakers on the same channel.
	 */
	public void setChannelLayout(float[][] positions, float[] gains,
								 MinimumPhaseFir[] filters,
								 float[] occlusionGains,
								 float[] lateSendGains) {
		int count = positions == null ? DEFAULT_DIRECT_SOURCES : positions.length;
		setChannelLayout(identityChannels(count), positions, gains, filters,
			occlusionGains, lateSendGains, null);
	}

	/**
	 * Adds the source-strength gains used by the late-reflection send. They
	 * exclude distance and broadband occlusion; the engine combines them with
	 * the smoothed occlusion gain, so the late bus is driven by source power
	 * rather than by the direct sound level at the listener.
	 *
	 * <p>Each entry is one direct source. {@code sourceChannels[i]} is the 5.1
	 * channel that source reproduces, so several sources may map to the same
	 * channel. Null positions fall back to the default virtual position for
	 * that channel.
	 */
	public void setChannelLayout(int[] sourceChannels, float[][] positions,
								 float[] gains, MinimumPhaseFir[] filters,
								 float[] occlusionGains, float[] lateSendGains) {
		setChannelLayout(sourceChannels, positions, gains, filters,
			occlusionGains, lateSendGains, null);
	}

	/**
	 * Full layout including the per-source direct propagation delay.
	 *
	 * <p>{@code delays[i]} is the extra flight time of that physical speaker
	 * relative to the nearest speaker of the current selection, in seconds. The
	 * engine reads the delayed raw channel instead of the current block, so
	 * several speakers on the same 5.1 channel keep their physical phase
	 * relationship instead of arriving in lockstep. The earliest speaker keeps
	 * delay 0, which preserves the existing media/A-V alignment.
	 */
	public void setChannelLayout(int[] sourceChannels, float[][] positions,
								 float[] gains, MinimumPhaseFir[] filters,
								 float[] occlusionGains, float[] lateSendGains,
								 float[] delays) {
		int count = sourceChannels == null ? DEFAULT_DIRECT_SOURCES
			: sourceChannels.length;
		count = Math.min(MAX_DIRECT_SOURCES, Math.max(0, count));
		float[][] nextPositions = new float[count][];
		float[] nextGains = new float[count];
		MinimumPhaseFir[] nextFilters = new MinimumPhaseFir[count];
		float[] nextOcclusionGains = new float[count];
		float[] nextLateSendGains = new float[count];
		float[] nextDelays = new float[count];
		int[] nextChannels = new int[count];
		double maxDelay = historySafeDelaySeconds();
		for (int i = 0; i < count; i++) {
			int channel = sourceChannels != null && i < sourceChannels.length
				? sourceChannels[i] : i;
			channel = Math.max(0, Math.min(CHANNELS - 1, channel));
			nextChannels[i] = channel;
			float[] position = positions != null && i < positions.length
				? positions[i] : null;
			nextPositions[i] = isValidPosition(position)
				? position.clone() : DEFAULT_POSITIONS[channel].clone();
			float gain = gains != null && i < gains.length ? gains[i] : 1.0f;
			nextGains[i] = Float.isFinite(gain)
				? Math.max(0.0f, Math.min(MAX_CHANNEL_SOURCE_GAIN, gain)) : 1.0f;
			MinimumPhaseFir filter = filters != null && i < filters.length
				? filters[i] : null;
			nextFilters[i] = filter == null ? MinimumPhaseFir.FLAT : filter;
			float occlusion = occlusionGains != null && i < occlusionGains.length
				? occlusionGains[i] : 1.0f;
			nextOcclusionGains[i] = Float.isFinite(occlusion)
				? Math.max(0.0f, Math.min(1.0f, occlusion)) : 1.0f;
			float lateSend = lateSendGains != null && i < lateSendGains.length
				? lateSendGains[i] : 1.0f;
			nextLateSendGains[i] = Float.isFinite(lateSend)
				? Math.max(0.0f, Math.min(8.0f, lateSend)) : 1.0f;
			float delay = delays != null && i < delays.length ? delays[i] : 0.0f;
			nextDelays[i] = Float.isFinite(delay)
				? (float) Math.max(0.0, Math.min(maxDelay, delay)) : 0.0f;
		}
		DirectLayout next = new DirectLayout(nextChannels, nextPositions,
			nextGains, nextFilters, nextOcclusionGains, nextLateSendGains,
			nextDelays);
		if (sameLayout(next)) {
			return;
		}
		directLayout = next;
		layoutVersion.incrementAndGet();
		if (rirEngineEnabled) {
			publishRirDirectLayout(next);
		}
	}

	private void publishCurrentRirDirect() {
		publishRirDirectLayout(directLayout);
	}

	/**
	 * Client-thread RIR preparation. The audio thread only sees the published
	 * convolver/kernel and never builds spectra or arrays during a block.
	 */
	private void publishRirDirectLayout(DirectLayout layout) {
		int count = Math.min(layout.channels().length,
			layout.positions().length);
		RirDirectPath path = rirDirectPath;
		if (path == null) {
			path = new RirDirectPath(SAMPLE_RATE, BLOCK_FRAMES);
			rirDirectPath = path;
		}
		List<MinimumPhaseFir> rirFilters = new ArrayList<>(count);
		MinimumPhaseFir[] filters = layout.filters();
		for (int i = 0; i < count; i++) {
			MinimumPhaseFir filter = i < filters.length ? filters[i] : null;
			rirFilters.add(filter == null ? MinimumPhaseFir.FLAT : filter);
		}
		path.publish(rirFilters);
	}

	private static int[] identityChannels(int count) {
		int length = Math.min(MAX_DIRECT_SOURCES, Math.max(0, count));
		int[] channels = new int[length];
		for (int i = 0; i < length; i++) {
			channels[i] = i % CHANNELS;
		}
		return channels;
	}

	private boolean sameLayout(DirectLayout next) {
		DirectLayout current = directLayout;
		int[] sourceChannels = next.channels();
		float[][] positions = next.positions();
		float[] gains = next.gains();
		MinimumPhaseFir[] filters = next.filters();
		float[] occlusionGains = next.occlusionGains();
		float[] lateSendGains = next.lateSendGains();
		float[] delays = next.delays();
		float[][] currentPositions = current.positions();
		float[] currentGains = current.gains();
		MinimumPhaseFir[] currentFilters = current.filters();
		float[] currentOcclusionGains = current.occlusionGains();
		float[] currentLateSendGains = current.lateSendGains();
		float[] currentDelays = current.delays();
		int[] currentChannels = current.channels();
		if (sourceChannels.length != currentChannels.length
			|| positions.length != currentPositions.length) {
			return false;
		}
		for (int i = 0; i < sourceChannels.length; i++) {
			if (sourceChannels[i] != currentChannels[i]) {
				return false;
			}
			for (int axis = 0; axis < 3; axis++) {
				if (Math.abs(positions[i][axis] - currentPositions[i][axis]) > 1.0e-4f) {
					return false;
				}
			}
			if (Math.abs(gains[i] - currentGains[i]) > 1.0e-4f) {
				return false;
			}
			if (filters[i] != currentFilters[i]) {
				return false;
			}
			if (Math.abs(occlusionGains[i] - currentOcclusionGains[i]) > 1.0e-4f) {
				return false;
			}
			if (Math.abs(lateSendGains[i] - currentLateSendGains[i]) > 1.0e-4f) {
				return false;
			}
			if (i >= currentDelays.length
				|| Math.abs(delays[i] - currentDelays[i]) > 1.0e-5f) {
				return false;
			}
		}
		return true;
	}

	private static boolean isValidPosition(float[] position) {
		return position != null && position.length == 3
			&& Float.isFinite(position[0]) && Float.isFinite(position[1])
			&& Float.isFinite(position[2]);
	}

	/**
	 * Replaces the early-reflection tap set. The audio thread keeps a fixed
	 * source pool; taps are matched by stable key so listener movement only
	 * updates delay/gain/position, while appearing/disappearing taps fade.
	 */
	public void setReflections(List<ReflectionSource> sources) {
		ReflectionSource[] next = sources == null ? new ReflectionSource[0]
			: sources.toArray(new ReflectionSource[0]);
		if (sameReflections(next, reflectionTargets)) {
			return;
		}
		reflectionTargets = next;
		reflectionVersion.incrementAndGet();
	}

	/**
	 * Updates the geometric late-reflection bus settings. The gain is derived
	 * from the room snapshot by the client thread; the audio thread only swaps
	 * this immutable value and keeps the previous tail until it arrives.
	 */
	public void setLateReflection(LateReflectionSettings settings) {
		LateReflectionSettings next = settings == null
			? LateReflectionSettings.OFF : settings;
		if (next.equals(lateSettings)) {
			return;
		}
		lateSettings = next;
		lateSettingsVersion.incrementAndGet();
		if (lateRirEnabled && next.enabled()) {
			prepareLateRirPathIfEnabled();
		}
	}

	/**
	 * Publishes the immutable order-2 geometric tap set for the late bus. The
	 * client thread only swaps this list; the audio thread applies it on the
	 * next {@code pump()}. Taps already carry path gain, speaker trim and the
	 * reflection FIR level, so the bus only adds delay and damping.
	 */
	public void setLateReflectionTaps(List<LateReflectionBus.Tap> taps) {
		setLateReflectionTaps(taps, lateBusMaxDelaySeconds(), 0.0f);
	}

	/**
	 * Publishes the tap set together with the playback acceptance limits: a
	 * maximum delay and a minimum gain amplitude. The playback layer derives
	 * both from the room RT60 and the listener-relative direct level; the bus
	 * only enforces them on the audio thread.
	 */
	public void setLateReflectionTaps(List<LateReflectionBus.Tap> taps,
									  double maxDelaySeconds, float minGain) {
		setLateReflectionTaps(taps, maxDelaySeconds, minGain, null);
	}

	/**
	 * Publishes the tap set together with the optional per-input, per-band EDR
	 * tail profile. The profile is only used by the late RIR composer; the
	 * discrete late bus ignores it.
	 */
	public void setLateReflectionTaps(List<LateReflectionBus.Tap> taps,
									  double maxDelaySeconds, float minGain,
									  LateTailProfile tailProfile) {
		List<LateReflectionBus.Tap> next;
		if (taps == null || taps.isEmpty()) {
			next = List.of();
		} else {
			List<LateReflectionBus.Tap> copy = new ArrayList<>(taps.size());
			for (LateReflectionBus.Tap tap : taps) {
				if (tap != null) {
					copy.add(tap);
				}
			}
			next = List.copyOf(copy);
		}
		double delay = Double.isFinite(maxDelaySeconds)
			? Math.max(0.0, maxDelaySeconds) : lateBusMaxDelaySeconds();
		float floor = Float.isNaN(minGain) ? 0.0f : Math.max(0.0f, minGain);
		LateTailProfile profile = tailProfile;
		TapState current = lateTaps;
		boolean limitsChanged = Math.abs(floor - current.minGain()) > 1.0e-4f
			|| Math.abs(delay - current.maxDelaySeconds()) > 1.0e-3;
		if (next.equals(current.taps()) && !limitsChanged
			&& java.util.Objects.equals(profile, current.tailProfile())) {
			return;
		}
		lateTaps = new TapState(next, delay, floor, profile);
		preparedLateBusTaps = lateBus.prepareTaps(next, delay, floor);
		preparedLateRequest = LateRirPath.prepareRequest(next, profile);
		if (lateRirEnabled && lateSettings.enabled()) {
			ensureLateRirPathOnClient();
		}
		lateReflectionVersion.incrementAndGet();
	}

	/** Maximum geometric delay accepted by the late bus, in seconds. */
	public static double lateBusMaxDelaySeconds() {
		return LATE_BUS_HISTORY_FRAMES / (double) SAMPLE_RATE;
	}

	/**
	 * Publishes the dynamic wet output layout: physical speaker points followed
	 * by ghost points. The audio thread applies it before the matching tap list
	 * so VBAP output indices and source positions stay consistent. {@code
	 * lfeIndex} marks the dedicated low-passed LFE wet point, or -1 when the
	 * layout has no LFE output.
	 */
	public void setWetLayout(int pointCount, float[][] positions) {
		setWetLayout(pointCount, positions, new int[0]);
	}

	public void setWetLayout(int pointCount, float[][] positions,
							 int[] lfeIndices) {
		int count = Math.max(0,
			Math.min(MAX_WET_SOURCES, pointCount));
		int[] lfe = sanitizeLfeIndices(lfeIndices, count);
		float[][] next = new float[count][];
		for (int index = 0; index < count; index++) {
			float[] position = positions != null && index < positions.length
				? positions[index] : null;
			next[index] = isValidPosition(position)
				? new float[]{position[0], position[1], position[2]}
				: DEFAULT_WET_POSITION;
		}
		WetState current = wetLayout;
		if (count == current.count()
			&& java.util.Arrays.equals(lfe, current.lfe())
			&& samePositions(next, current.positions())) {
			return;
		}
		wetLayout = new WetState(count, next, lfe);
		wetLayoutVersion.incrementAndGet();
	}

	private static int[] sanitizeLfeIndices(int[] indices, int count) {
		if (indices == null || indices.length == 0 || count <= 0) {
			return new int[0];
		}
		int[] sorted = indices.clone();
		java.util.Arrays.sort(sorted);
		int[] unique = new int[sorted.length];
		int size = 0;
		for (int index : sorted) {
			if (index < 0 || index >= count) {
				continue;
			}
			if (size == 0 || unique[size - 1] != index) {
				unique[size++] = index;
			}
		}
		return java.util.Arrays.copyOf(unique, size);
	}

	private static boolean samePositions(float[][] first, float[][] second) {
		if (first.length != second.length) {
			return false;
		}
		for (int index = 0; index < first.length; index++) {
			if (first[index][0] != second[index][0]
				|| first[index][1] != second[index][1]
				|| first[index][2] != second[index][2]) {
				return false;
			}
		}
		return true;
	}

	/**
	 * Safe delay for the per-tap raw history. One processing block is reserved
	 * because the current block is written before the delayed read starts.
	 */
	public static double rawHistoryMaxDelaySeconds() {
		return (RAW_HISTORY_FRAMES - BLOCK_FRAMES) / (double) SAMPLE_RATE;
	}

	/** Shared capacity limit for paths that may use either reflection path. */
	public static double historySafeDelaySeconds() {
		return Math.min(rawHistoryMaxDelaySeconds(), lateBusMaxDelaySeconds());
	}

	/**
	 * Per-context OpenAL source limit reported by the device, or {@code -1}
	 * before any engine opens. OpenAL Soft 1.23.1 defaults to 256 (255 mono +
	 * 1 stereo) per context; an {@code alsoft.ini} {@code [general] sources}
	 * value can lower this.
	 */
	public static int openAlSourceLimit() {
		int mono = openAlMonoSources;
		int stereo = openAlStereoSources;
		return mono < 0 || stereo < 0 ? -1 : mono + stereo;
	}

	/** Current allocated direct-source count (one per active physical speaker). */
	public int directSourceCount() {
		return directSourceCount;
	}

	/** Immutable snapshot for {@code /cinema_rir}. */
	public record RirDiagnostics(boolean enabled, boolean active, int channels,
								 int blockFrames, int latencyFrames,
								 int kernelFrames, int partitions,
								 String solverId, long roomVersion,
								 long speakerVersion, long processedBlocks,
								 double averageBlockMillis,
								 double corePercent,
								 double lateBlockMillis,
								 double lateCorePercent,
								 boolean lateRirActive,
								 long lateRirBlocks) {
	}

	public RirDiagnostics rirDiagnostics() {
		RirDirectPath path = rirDirectPath;
		RirDirectPath.PreparedInfo info = path == null ? null
			: path.preparedInfo();
		LateRirPath latePath = lateRirPath;
		boolean lateRirActive = latePath != null && latePath.ready();
		long lateRirBlocks = latePath == null ? 0L
			: latePath.processedBlocks();
		double lateMillis = lateDspNanos / 1.0e6;
		double lateCore = lateDspNanos / 1.0e9
			/ (BLOCK_FRAMES / (double) SAMPLE_RATE) * 100.0;
		if (info == null) {
			return new RirDiagnostics(rirEngineEnabled, false, 0, BLOCK_FRAMES,
				0, 0, 0, "", 0L, 0L, 0L, 0.0, 0.0, lateMillis, lateCore,
				lateRirActive, lateRirBlocks);
		}
		return new RirDiagnostics(rirEngineEnabled, info.channels() > 0,
			info.channels(), BLOCK_FRAMES, 0, info.frames(), info.partitions(),
			info.solverId(), info.roomVersion(), info.speakerVersion(),
			path.processedBlocks(), path.averageBlockMillis(),
			path.corePercent(SAMPLE_RATE), lateMillis, lateCore,
			lateRirActive, lateRirBlocks);
	}

	/** Clears the direct RIR history without rebuilding the kernels. */
	public void resetRirDirect() {
		rirResetRequested = true;
	}

	/** Debug summary of the late-RIR worker state. */
	public String lateRirStatus() {
		LateRirPath path = lateRirPath;
		if (path == null) {
			return "absent";
		}
		return String.format(java.util.Locale.ROOT,
			"ready=%s baking=%s requests=%d bakes=%d error=%s",
			path.ready(), path.baking(), path.requestCount(),
			path.bakeCount(), path.lastError().isEmpty() ? "-"
				: path.lastError());
	}

	/** Installs a per-source low RIR set and enables the R3 low path. */
	public void setLowRirSet(LowRirSet set) {
		if (set == null || set.entries().isEmpty()) {
			lowFrequencyPath = null;
			r3LowEnabled = false;
			return;
		}
		int count = Math.min(MAX_DIRECT_SOURCES, set.entries().size());
		LowFrequencyPath path = new LowFrequencyPath(count, SAMPLE_RATE,
			BLOCK_FRAMES, 5.0);
		path.setPending(path.prepare(set));
		lowFrequencyPath = path;
		r3PathChannels = -1;
		r3LowEnabled = true;
		lowCalibrationGain = 1.0f;
		CinemaLog.info(CinemaLog.AUDIO,
			"R3 low path loaded: {} sources, shift {} frames, {} frames",
			count, path.globalShift(), path.preparedFrames());
	}

	public void setR3LowGainDb(float db) {
		double clamped = Float.isFinite(db)
			? Math.max(-24.0, Math.min(24.0, db)) : 0.0;
		float gain = (float) Math.pow(10.0, clamped / 20.0);
		r3LowGain = Float.isFinite(gain) ? gain : 1.0f;
	}

	/** Linear R3 low gain, for the offline IR renderer. */
	public float r3LowGainLinear() {
		return r3LowGain;
	}

	public void setLowCalibrationGain(float gain) {
		lowCalibrationGain = Float.isFinite(gain)
			? Math.max(0.01f, Math.min(1_000.0f, gain)) : 1.0f;
	}

	public float lowCalibrationGainLinear() {
		return lowCalibrationGain;
	}

	public String lowFrequencyStatus() {
		LowFrequencyPath path = lowFrequencyPath;
		if (path == null) {
			return "none";
		}
		return String.format(java.util.Locale.ROOT,
			"enabled=%s channels=%d shift=%d frames=%d gain=%.2f cal=%.2f",
			r3LowEnabled, path.channels(), path.globalShift(),
			path.preparedFrames(), r3LowGain, lowCalibrationGain);
	}

	/** Current allocated reflection-source count. */
	public int reflectionSourceCount() {
		return reflectionSourceBudget;
	}

	/**
	 * Latest active source snapshot for the debug overlay. The list is published
	 * by the audio thread and positions are listener-relative. It contains
	 * direct and reflection sources only; wet points come from the playback
	 * layout because they carry physical/ghost/order metadata.
	 */
	public List<DebugSource> debugSources() {
		return debugSources;
	}

	/** History-capacity playback cap. There is no separate geometric ceiling. */
	public static double maxReflectionDelaySeconds() {
		return historySafeDelaySeconds();
	}

	private static boolean sameReflections(ReflectionSource[] first,
										   ReflectionSource[] second) {
		if (first.length != second.length) {
			return false;
		}
		for (int i = 0; i < first.length; i++) {
			ReflectionSource a = first[i];
			ReflectionSource b = second[i];
			if (a == null || b == null) {
				if (a != b) {
					return false;
				}
				continue;
			}
			if (!a.key().equals(b.key()) || a.channel() != b.channel()
				|| a.filter() != b.filter()
				|| Math.abs(a.gain() - b.gain()) > 1.0e-4f
				|| Math.abs(a.delaySeconds() - b.delaySeconds()) > 1.0e-6
				|| Math.abs(a.x() - b.x()) > 1.0e-4f
				|| Math.abs(a.y() - b.y()) > 1.0e-4f
				|| Math.abs(a.z() - b.z()) > 1.0e-4f) {
				return false;
			}
		}
		return true;
	}

	/**
	 * Matches the latest tap set to the fixed source pool. Existing keys keep
	 * their source and only update targets; new keys fade in; removed keys fade
	 * out. The audio thread never allocates or deletes OpenAL objects here.
	 */
	private void applyReflectionTargets() {
		int version = reflectionVersion.get();
		if (version == appliedReflectionVersion) {
			return;
		}
		ReflectionSource[] targets = reflectionTargets;
		for (ReflectionSlot slot : reflectionSlots) {
			if (slot != null) {
				slot.assigned = false;
			}
		}
		reflectionSeenKeys.clear();
		boolean retry = false;
		for (ReflectionSource target : targets) {
			if (target == null || target.key().isEmpty()
				|| !reflectionSeenKeys.add(target.key())) {
				continue;
			}
			ReflectionSlot slot = findReflectionSlot(target.key());
			if (slot == null) {
				slot = idleReflectionSlot();
			}
			if (slot == null) {
				// A fading slot may still have full-volume blocks queued. Do
				// not cut it short; retry this tap after the fade retires.
				retry = true;
				continue;
			}
			if (!target.key().equals(slot.key)) {
				// Fresh key: snap position/delay and fade the samples in. The
				// delay snap is hidden by the fade and avoids a long glide
				// from an unrelated tap's delay.
				firBackend.reset(slot.streamId);
				slot.key = target.key();
				slot.envelope = 0.0f;
				slot.envelopeStep = 1.0f / REFLECTION_FADE_FRAMES;
				slot.gain = target.gain();
				slot.appliedGain = Float.NaN;
				slot.delayFrames = reflectionDelayFrames(target.delaySeconds());
				slot.position[0] = target.x();
				slot.position[1] = target.y();
				slot.position[2] = target.z();
				setOpenAlPosition(slot.source, target.x(), target.y(),
					target.z());			} else if (slot.fadingOut) {
				// The same tap reappeared while fading out; reverse the fade.
				slot.envelopeStep = 1.0f / REFLECTION_FADE_FRAMES;
			}
			slot.assigned = true;
			slot.fadingOut = false;
			slot.channel = target.channel();
			slot.targetPosition[0] = target.x();
			slot.targetPosition[1] = target.y();
			slot.targetPosition[2] = target.z();
			slot.targetGain = target.gain();
			slot.targetDelayFrames = reflectionDelayFrames(
				target.delaySeconds());
			if (slot.filter != target.filter()) {
				slot.filter = target.filter();
				firBackend.setFilter(slot.streamId, target.filter());
			}
		}
		for (ReflectionSlot slot : reflectionSlots) {
			if (slot != null && !slot.key.isEmpty() && !slot.assigned
				&& !slot.fadingOut) {
				slot.fadingOut = true;
				slot.envelopeStep = -1.0f / REFLECTION_FADE_FRAMES;
			}
		}
		if (!retry) {
			appliedReflectionVersion = version;
		}
	}

	private ReflectionSlot findReflectionSlot(String key) {
		for (ReflectionSlot slot : reflectionSlots) {
			if (slot != null && key.equals(slot.key)) {
				return slot;
			}
		}
		return null;
	}

	private ReflectionSlot idleReflectionSlot() {
		for (ReflectionSlot slot : reflectionSlots) {
			if (slot != null && slot.key.isEmpty()) {
				return slot;
			}
		}
		return null;
	}

	private static double reflectionDelayFrames(double seconds) {
		return Math.max(0.0,
			Math.min(maxReflectionDelaySeconds(), seconds)) * SAMPLE_RATE;
	}

	/**
	 * Direct propagation delay in frames. Uses the raw-history capacity (not
	 * the room reflection budget) because the direct path is not a geometric
	 * excess path.
	 */
	private static double directDelayFramesFor(double seconds) {
		double safe = Double.isFinite(seconds) ? seconds : 0.0;
		return Math.max(0.0,
			Math.min(historySafeDelaySeconds(), safe)) * SAMPLE_RATE;
	}

	private static float[][] defaultRenderedPositions() {
		float[][] positions = new float[MAX_DIRECT_SOURCES][3];
		for (int i = 0; i < DEFAULT_DIRECT_SOURCES; i++) {
			System.arraycopy(DEFAULT_POSITIONS[i], 0, positions[i], 0, 3);
		}
		return positions;
	}

	private static float[] defaultMaxGains() {
		float[] gains = new float[MAX_DIRECT_SOURCES];
		Arrays.fill(gains, 1.0f);
		return gains;
	}

	/**
	 * Queries the per-context source limit. OpenAL Soft exposes the allocated
	 * mono/stereo counts as device attributes after the context is created.
	 */
	private static void querySourceLimit(long device) {
		int mono = ALC10.alcGetInteger(device, ALC11.ALC_MONO_SOURCES);
		int stereo = ALC10.alcGetInteger(device, ALC11.ALC_STEREO_SOURCES);
		openAlMonoSources = mono;
		openAlStereoSources = stereo;
		int limit = mono + stereo;
		if (mono < 0 || stereo < 0 || limit <= 0) {
			CinemaLog.warn(CinemaLog.AUDIO,
				"OpenAL source limit unavailable; engine budget is {}", MAX_SOURCES);
			return;
		}
		CinemaLog.info(CinemaLog.AUDIO,
			"OpenAL source limit: {} total ({} mono + {} stereo); engine budget {}",
			limit, mono, stereo, MAX_SOURCES);
		if (limit < MAX_SOURCES) {
			CinemaLog.warn(CinemaLog.AUDIO,
				"OpenAL source limit {} is below the {} source budget; "
					+ "reflection allocation may fail (check alsoft.ini [general] sources)",
				limit, MAX_SOURCES);
		}
	}

	private boolean ensureCinemaContext() {
		if (contextHandle == NULL) {
			return false;
		}
		if (threadLocalContext) {
			long current = EXTThreadLocalContext.alcGetThreadContext();
			if (current != contextHandle) {
				boolean set = EXTThreadLocalContext.alcSetThreadContext(contextHandle);
				long restored = EXTThreadLocalContext.alcGetThreadContext();
				if (!set || restored != contextHandle) {
					CinemaLog.warn(CinemaLog.AUDIO,
						"cinema OpenAL thread context unavailable (current=0x{}, expected=0x{})",
						Long.toHexString(restored), Long.toHexString(contextHandle));
					return false;
				}
				CinemaLog.warn(CinemaLog.AUDIO,
					"restored cinema OpenAL thread context on the audio thread");
			}
			return true;
		}
		if (ALC10.alcGetCurrentContext() == contextHandle) {
			return true;
		}
		CinemaLog.warn(CinemaLog.AUDIO,
			"cinema OpenAL context is not current; skipping audio work");
		return false;
	}

	private void run() {
		try {
			previousGlobalContext = ALC10.alcGetCurrentContext();
			try {
				previousProcessCaps = AL.getCapabilities();
			} catch (IllegalStateException ignored) {
				// No process-wide caps yet; fall back to creating them below.
			}
			rebuildOpenAlBackend(MinecraftOpenAl.snapshot());
			boolean pumpFailureLogged = false;
			while (running.get()) {
				OpenAlDeviceSnapshot snapshot = MinecraftOpenAl.snapshot();
				boolean needsRebuild = openAlPlan.requiresRebuild(snapshot);
				if (needsRebuild && !snapshot.equals(failedOpenAlSnapshot)) {
					rebuildOpenAlBackend(snapshot);
				}
				if (openAlPlan.source() != OpenAlDevicePlan.Source.NONE) {
					try {
						pump();
					} catch (Throwable t) {
						// A transient OpenAL/device error (for example a failed
						// query on a device that is closing) must not kill the
						// audio thread for the rest of the session. Log the first
						// failure with its stack trace and keep pumping; the loop
						// keeps the last published clock and resumes when the
						// context works again.
						if (!pumpFailureLogged) {
							pumpFailureLogged = true;
							CinemaLog.warn(CinemaLog.AUDIO,
								"audio pump failed; keeping the audio thread alive", t);
						}
					}
				}
				Thread.sleep(5);
			}
		} catch (InterruptedException ignored) {
			// stop() interrupts the pump loop.
		} catch (Throwable t) {
			CinemaLog.error(CinemaLog.AUDIO, "engine failed", t);
		} finally {
			resetQueue.failAll();
			cleanup();
			if (lateRirPath != null) {
				lateRirPath.close();
				lateRirPath = null;
			}
			// The backend lifecycle is owned by the thread: reset()/flush()
			// only reset its state, so closing here (and only here) is what
			// makes a later restart create a fresh backend.
			firBackend.close();
			// Never replace Minecraft's process-wide OpenAL context/capabilities.
			detachOpenAlContext();
			AL.setCurrentThread(previousProcessCaps);
		}
	}

	private void rebuildOpenAlBackend(OpenAlDeviceSnapshot snapshot) {
		boolean hadBackend = openAlPlan.source() != OpenAlDevicePlan.Source.NONE;
		OpenAlDevicePlan previous = openAlPlan;
		try {
			if (hadBackend) {
				releaseOpenAlBackendForReconfigure();
			}
			openAlPlan = initializeOpenAlBackend(snapshot);
			failedOpenAlSnapshot = null;
			resetTransportForDeviceRebuild();
			if (hadBackend) {
				CinemaLog.info(CinemaLog.AUDIO,
					"OpenAL backend switched {} -> {} (generation={})",
					previous.source(), openAlPlan.source(),
					snapshot.generation());
			}
		} catch (Throwable t) {
			failedOpenAlSnapshot = snapshot;
			openAlPlan = OpenAlDevicePlan.NONE;
			CinemaLog.error(CinemaLog.AUDIO,
				"OpenAL backend initialization failed; waiting for a device change", t);
			releaseOpenAlBackendForReconfigure();
		}
	}

	private OpenAlDevicePlan initializeOpenAlBackend(OpenAlDeviceSnapshot snapshot) {
		threadLocalContext = false;
		contextHandle = NULL;
		deviceHandle = NULL;
		ownsDevice = false;
		boolean borrowed = snapshot != null && snapshot.available();
		long device;
		if (borrowed) {
			device = snapshot.device();
		} else {
			CinemaLog.warn(CinemaLog.AUDIO,
				"Minecraft OpenAL device unavailable; opening a fallback device");
			device = ALC10.alcOpenDevice((CharSequence) null);
		}
		if (device == NULL) {
			throw new IllegalStateException("alcOpenDevice() failed");
		}
		deviceHandle = device;
		ownsDevice = !borrowed;
		ALCCapabilities deviceCaps = ALC.createCapabilities(device);
		threadLocalContext = deviceCaps.ALC_EXT_thread_local_context
			|| ALC10.alcIsExtensionPresent(device,
				"ALC_EXT_thread_local_context");
		long context = ALC10.alcCreateContext(device, (IntBuffer) null);
		if (context == NULL) {
			throw new IllegalStateException("alcCreateContext() failed");
		}
		contextHandle = context;
		if (threadLocalContext) {
			EXTThreadLocalContext.alcSetThreadContext(context);
		} else if (previousGlobalContext == NULL) {
			CinemaLog.warn(CinemaLog.AUDIO,
				"ALC_EXT_thread_local_context unavailable; using process-wide context without Minecraft");
			ALC10.alcMakeContextCurrent(context);
		} else {
			throw new IllegalStateException(
				"ALC_EXT_thread_local_context unavailable while Minecraft owns "
					+ "the process-wide OpenAL context; refusing to disturb it");
		}
		if (previousProcessCaps != null) {
			// Reuse Minecraft's AL function pointers. Calling
			// AL.createCapabilities() here replaces LWJGL's process-wide ICD
			// with the cinema context and upsets SoundEngine at shutdown.
			AL.setCurrentThread(previousProcessCaps);
		} else {
			AL.createCapabilities(deviceCaps);
		}
		CinemaLog.info(CinemaLog.AUDIO, "OpenAL {} on {} (sharedCaps={}, threadLocal={})",
			AL10.alGetString(AL10.AL_VERSION),
			ALC10.alcGetString(device, ALC10.ALC_DEVICE_SPECIFIER),
			previousProcessCaps != null, threadLocalContext);
		if (threadLocalContext) {
			CinemaLog.info(CinemaLog.AUDIO,
				"OpenAL contexts: process=0x{} thread=0x{} cinema=0x{}",
				Long.toHexString(ALC10.alcGetCurrentContext()),
				Long.toHexString(EXTThreadLocalContext.alcGetThreadContext()),
				Long.toHexString(context));
		}
		querySourceLimit(device);
		ensureCinemaContext();

		setupSources();
		if (!firBackendPrewarmed) {
			firBackend.prewarm();
			firBackendPrewarmed = true;
		}
		return borrowed
			? OpenAlDevicePlan.borrowed(snapshot)
			: OpenAlDevicePlan.fallback(device, snapshot == null
				? 0L : snapshot.generation());
	}

	private void releaseOpenAlBackendForReconfigure() {
		try {
			cleanup();
		} catch (Throwable t) {
			CinemaLog.warn(CinemaLog.AUDIO,
				"OpenAL cleanup failed during device switch", t);
		} finally {
			try {
				detachOpenAlContext();
				AL.setCurrentThread(previousProcessCaps);
			} catch (Throwable t) {
				CinemaLog.warn(CinemaLog.AUDIO,
					"OpenAL context detach failed during device switch", t);
			}
			long context = contextHandle;
			long device = deviceHandle;
			boolean owned = ownsDevice;
			contextHandle = NULL;
			deviceHandle = NULL;
			ownsDevice = false;
			threadLocalContext = false;
			try {
				if (context != NULL) {
					ALC10.alcDestroyContext(context);
				}
			} catch (Throwable t) {
				CinemaLog.warn(CinemaLog.AUDIO,
					"OpenAL context destroy failed during device switch", t);
			}
			try {
				if (device != NULL && owned) {
					ALC10.alcCloseDevice(device);
				}
			} catch (Throwable t) {
				CinemaLog.warn(CinemaLog.AUDIO,
					"OpenAL device close failed during device switch", t);
			}
			openAlPlan = OpenAlDevicePlan.NONE;
			forgetOpenAlHandles();
		}
	}

	private void detachOpenAlContext() {
		if (threadLocalContext) {
			EXTThreadLocalContext.alcSetThreadContext(NULL);
		} else if (previousGlobalContext != NULL) {
			ALC10.alcMakeContextCurrent(previousGlobalContext);
		} else {
			ALC10.alcMakeContextCurrent(NULL);
		}
	}

	private void resetTransportForDeviceRebuild() {
		boolean shouldResume = started || startRequested;
		masterQueue.clear();
		started = false;
		startRequested = shouldResume;
		appliedPaused = false;
		scheduledStartSystemNanos = 0;
		latencySeconds = 0;
		clearPeakHistory();
		resetDspState();
	}

	private void setupSources() {
		if (!ensureCinemaContext()) {
			throw new IllegalStateException(
				"cinema OpenAL context is not current on the audio thread");
		}
		AL10.alListener3f(AL10.AL_POSITION, 0f, 0f, 0f);
		AL10.alListenerfv(AL10.AL_ORIENTATION, new float[]{0f, 0f, -1f, 0f, 1f, 0f});
		// Distance and air absorption are applied in Java: source positions are
		// listener-relative, AL_GAIN carries 1/max(r,1), and the combined direct
		// FIR carries the frequency-dependent part. AL_NONE prevents double
		// attenuation.
		AL10.alDistanceModel(AL10.AL_NONE);
		float32Buffers = supportsFloat32();
		appliedLayoutVersion = -1;
		lastPositionUpdateNanos = 0L;
		lastGainUpdateNanos = 0L;

		directSourceCount = 0;
		ensureDirectSourceCount(0);
		CinemaLog.info(CinemaLog.AUDIO, "source buffers are {}; distance model AL_NONE",
			float32Buffers ? "32-bit float" : "16-bit integer");
		setupReflectionSources();
		if (lateSettings.enabled()) {
			resizeReflectionPool(computeReflectionSourceBudget(
				directSourceCount, WET_SOURCES));
			setupWetSources();
		}
		applyChannelLayout();
		applyChannelGains();
		CinemaLog.info(CinemaLog.AUDIO,
			"audio sources ready: direct={} reflection={} wet={} threadLocal={} processCtx=0x{} threadCtx=0x{}",
			directSourceCount, reflectionSourceBudget, WET_SOURCES,
			threadLocalContext, Long.toHexString(ALC10.alcGetCurrentContext()),
			Long.toHexString(threadLocalContext
				? EXTThreadLocalContext.alcGetThreadContext() : 0L));
		checkError("setupSources");
	}

	private void ensureDirectSourceCount(int desired) {
		int target = Math.max(0, Math.min(MAX_DIRECT_SOURCES, desired));
		while (directSourceCount < target) {
			if (!allocateDirectSource(directSourceCount)) {
				CinemaLog.warn(CinemaLog.AUDIO,
					"could not allocate direct source {} of {}; OpenAL source limit {}",
					directSourceCount, target, openAlSourceLimit());
				break;
			}
			directSourceCount++;
		}
		while (directSourceCount > target) {
			directSourceCount--;
			releaseDirectSource(directSourceCount);
		}
	}

	private boolean allocateDirectSource(int index) {
		if (!ensureCinemaContext()) {
			return false;
		}
		sources[index] = alGenSources();
		if (sources[index] == 0) {
			return false;
		}
		freeBuffers[index].clear();
		for (int j = 0; j < BUFFER_COUNT; j++) {
			buffers[index][j] = alGenBuffers();
			freeBuffers[index].addLast(buffers[index][j]);
		}
		if (float32Buffers) {
			monoFloatBuffers[index] = BufferUtils.createFloatBuffer(BLOCK_FRAMES);
			monoShortBuffers[index] = null;
		} else {
			monoShortBuffers[index] = BufferUtils.createShortBuffer(BLOCK_FRAMES);
			monoFloatBuffers[index] = null;
		}
		alSourcei(sources[index], AL_SOURCE_RELATIVE, AL_TRUE);
		alSourcef(sources[index], AL_MAX_GAIN, MAX_SOURCE_GAIN);
		alSourcef(sources[index], AL_MIN_GAIN, 0.0f);
		alSourcef(sources[index], AL_GAIN, 0.0f);
		appliedGains[index] = Float.NaN;
		Arrays.fill(directPeakHistory[index], 0.0f);
		firBackend.reset(index);
		directDelayFrames[index] = 0.0;
		directTargetDelayFrames[index] = 0.0;
		return true;
	}

	private void releaseDirectSource(int index) {
		if (sources[index] != 0) {
			alSourceStop(sources[index]);
			alDeleteSources(sources[index]);
			sources[index] = 0;
		}
		for (int j = 0; j < BUFFER_COUNT; j++) {
			if (buffers[index][j] != 0) {
				alDeleteBuffers(buffers[index][j]);
				buffers[index][j] = 0;
			}
		}
		freeBuffers[index].clear();
		monoFloatBuffers[index] = null;
		monoShortBuffers[index] = null;
		appliedGains[index] = Float.NaN;
		Arrays.fill(directPeakHistory[index], 0.0f);
		firBackend.reset(index);
		directDelayFrames[index] = 0.0;
		directTargetDelayFrames[index] = 0.0;
	}

	private void setupReflectionSources() {
		reflectionFloatScratch = BufferUtils.createFloatBuffer(BLOCK_FRAMES);
		reflectionShortScratch = BufferUtils.createShortBuffer(BLOCK_FRAMES);
		for (int index = 0; index < reflectionSlots.length; index++) {
			releaseReflectionSlot(index);
		}
		reflectionSourceBudget = 0;
		resizeReflectionPool(computeReflectionSourceBudget(directSourceCount));
		appliedReflectionVersion = -1;
		clearRawHistory();
		CinemaLog.info(CinemaLog.AUDIO, "{} reflection sources allocated",
			reflectionSourceBudget);
		if (reflectionSourceBudget < MAX_REFLECTION_SOURCES) {
			int limit = openAlSourceLimit();
			int effective = Math.min(MAX_SOURCES,
				limit > 0 ? limit : MAX_SOURCES);
			int wet = wetSourcesAllocated ? WET_SOURCES : 0;
			int expected = Math.max(0, Math.min(MAX_REFLECTION_SOURCES,
				effective - directSourceCount - wet));
			if (reflectionSourceBudget < expected) {
				CinemaLog.warn(CinemaLog.AUDIO,
					"reflection pool limited to {} of {} expected sources by "
						+ "OpenAL source limit {}; lower source counts also "
						+ "reduce premium reflection capacity",
					reflectionSourceBudget, expected, openAlSourceLimit());
			}
		}
	}

	private boolean allocateReflectionSlot(int index) {
		if (!ensureCinemaContext()) {
			return false;
		}
		ReflectionSlot slot = new ReflectionSlot(MAX_DIRECT_SOURCES + index);
		slot.source = alGenSources();
		if (slot.source == 0) {
			return false;
		}
		for (int i = 0; i < BUFFER_COUNT; i++) {
			slot.buffers[i] = alGenBuffers();
			uploadSilence(slot.buffers[i], BLOCK_FRAMES);
			slot.freeBuffers.addLast(slot.buffers[i]);
		}
		alSourcei(slot.source, AL_SOURCE_RELATIVE, AL_TRUE);
		alSourcef(slot.source, AL_MAX_GAIN, MAX_SOURCE_GAIN);
		alSourcef(slot.source, AL_MIN_GAIN, 0.0f);
		alSourcef(slot.source, AL_GAIN, 0.0f);
		reflectionSlots[index] = slot;
		return true;
	}

	private void releaseReflectionSlot(int index) {
		ReflectionSlot slot = reflectionSlots[index];
		reflectionSlots[index] = null;
		if (slot == null) {
			return;
		}
		if (slot.source != 0) {
			alSourceStop(slot.source);
			alDeleteSources(slot.source);
			slot.source = 0;
		}
		for (int buffer : slot.buffers) {
			if (buffer != 0) {
				alDeleteBuffers(buffer);
			}
		}
		Arrays.fill(slot.buffers, 0);
		slot.freeBuffers.clear();
	}

	private void resizeReflectionPool(int desired) {
		int target = Math.max(0, Math.min(MAX_REFLECTION_SOURCES, desired));
		if (target == reflectionSourceBudget) {
			return;
		}
		if (target > reflectionSourceBudget) {
			for (int index = reflectionSourceBudget; index < target; index++) {
				if (!allocateReflectionSlot(index)) {
					target = index;
					break;
				}
			}
		} else {
			for (int index = reflectionSourceBudget - 1; index >= target; index--) {
				releaseReflectionSlot(index);
			}
		}
		reflectionSourceBudget = target;
		appliedReflectionVersion = -1;
	}

	private int computeReflectionSourceBudget(int directSources) {
		int wet = wetSourcesAllocated ? WET_SOURCES : 0;
		return computeReflectionSourceBudget(directSources, wet);
	}

	private int computeReflectionSourceBudget(int directSources,
											  int wetSources) {
		int limit = openAlSourceLimit();
		int effective = Math.min(MAX_SOURCES,
			limit > 0 ? limit : MAX_SOURCES);
		int wet = Math.max(0, Math.min(WET_SOURCES, wetSources));
		return Math.max(0, Math.min(MAX_REFLECTION_SOURCES,
			effective - directSources - wet));
	}

	private void setupWetSources() {
		if (wetSourcesAllocated) {
			return;
		}
		lateBus.setOutputCount(WET_SOURCES);
		for (int channel = 0; channel < WET_SOURCES; channel++) {
			wetFreeBuffers[channel].clear();
			wetSources[channel] = alGenSources();
			for (int i = 0; i < BUFFER_COUNT; i++) {
				wetBuffers[channel][i] = alGenBuffers();
				uploadSilence(wetBuffers[channel][i], BLOCK_FRAMES);
				wetFreeBuffers[channel].addLast(wetBuffers[channel][i]);
			}
			alSourcei(wetSources[channel], AL_SOURCE_RELATIVE, AL_TRUE);
			alSourcef(wetSources[channel], AL_MAX_GAIN, MAX_SOURCE_GAIN);
			alSourcef(wetSources[channel], AL_MIN_GAIN, 0.0f);
			alSourcef(wetSources[channel], AL_GAIN, 0.0f);
			float[] position = channel < wetPointPositions.length
				? wetPointPositions[channel]
				: DEFAULT_WET_POSITION;
			setOpenAlPosition(wetSources[channel],
				position[0], position[1], position[2]);
		}
		wetSourcesAllocated = true;
		resetLateReflection();
		CinemaLog.info(CinemaLog.AUDIO, "{} late-reflection wet sources allocated",
			WET_SOURCES);
	}

	/**
	 * Stops and releases the wet-source pool. The code stays available for a
	 * later enable, but a disabled late-reflection bus should not keep six
	 * sources allocated.
	 */
	private void releaseWetSources() {
		if (!wetSourcesAllocated) {
			return;
		}
		for (int channel = 0; channel < WET_SOURCES; channel++) {
			if (wetSources[channel] != 0) {
				alSourceStop(wetSources[channel]);
				alDeleteSources(wetSources[channel]);
				wetSources[channel] = 0;
			}
			for (int buffer : wetBuffers[channel]) {
				if (buffer != 0) {
					alDeleteBuffers(buffer);
				}
			}
			Arrays.fill(wetBuffers[channel], 0);
			wetFreeBuffers[channel].clear();
		}
		wetSourcesAllocated = false;
		wetTrimGain = 0.0f;
		appliedWetGain = Float.NaN;
		appliedWetPointCount = -1;
		appliedLateReflectionVersion = -1;
		appliedWetLayoutVersion = -1;
		lateBus.clear();
		CinemaLog.info(CinemaLog.AUDIO, "late-reflection wet sources released");
	}

	private void clearRawHistory() {
		for (float[] history : rawHistory) {
			Arrays.fill(history, 0.0f);
		}
		rawHistoryWriteFrame = Long.MIN_VALUE;
	}

	private void uploadSilence(int buffer, int frames) {
		uploadSamples(buffer, silenceScratch, frames);
	}

	private void uploadSamples(int buffer, float[] samples, int frames) {
		if (float32Buffers) {
			FloatBuffer data = reflectionFloatScratch;
			putFiniteSamples(data, samples, frames);
			alBufferData(buffer, EXTFloat32.AL_FORMAT_MONO_FLOAT32, data,
				SAMPLE_RATE);
		} else {
			ShortBuffer data = reflectionShortScratch;
			data.clear();
			for (int i = 0; i < frames; i++) {
				float value = samples[i];
				if (!Float.isFinite(value)) {
					value = 0.0f;
				}
				value = Math.max(-1.0f, Math.min(1.0f, value));
				data.put((short) Math.round(value * 32767.0f));
			}
			data.flip();
			alBufferData(buffer, AL_FORMAT_MONO16, data, SAMPLE_RATE);
		}
	}

	/**
	 * Copies mono samples into a reusable float32 OpenAL staging buffer.
	 * Non-finite values are silenced instead of reaching the driver as NaN or
	 * infinity.
	 */
	static void putFiniteSamples(FloatBuffer target, float[] samples,
								 int frames) {
		target.clear();
		for (int i = 0; i < frames; i++) {
			float value = samples[i];
			target.put(Float.isFinite(value) ? value : 0.0f);
		}
		target.flip();
	}

	private static boolean supportsFloat32() {
		try {
			ALCapabilities caps = AL.getCapabilities();
			return caps.AL_EXT_FLOAT32;
		} catch (IllegalStateException ignored) {
			return false;
		}
	}

	private void applyChannelLayout() {
		int version = layoutVersion.get();
		DirectLayout layout = directLayout;
		appliedLayout = layout;
		int[] mappings = layout.channels();
		float[][] positions = layout.positions();
		MinimumPhaseFir[] filters = layout.filters();
		float[] occlusionGains = layout.occlusionGains();
		float[] lateSendGains = layout.lateSendGains();
		int desired = Math.min(MAX_DIRECT_SOURCES, Math.max(0,
			Math.min(mappings.length, positions.length)));
		int previousCount = directSourceCount;
		// Shrink the reflection pool before growing the direct pool so the
		// combined source count never exceeds the OpenAL budget.
		if (desired > previousCount) {
			resizeReflectionPool(computeReflectionSourceBudget(desired));
		}
		ensureDirectSourceCount(desired);
		if (desired < previousCount) {
			resizeReflectionPool(computeReflectionSourceBudget(directSourceCount));
		}
		int count = Math.min(directSourceCount, desired);
		boolean firstLayout = appliedLayoutVersion < 0
			|| lastPositionUpdateNanos == 0L;
		for (int i = 0; i < count; i++) {
			MinimumPhaseFir filter = i < filters.length
				? filters[i] : MinimumPhaseFir.FLAT;
			firBackend.setFilter(i, filter == null
				? MinimumPhaseFir.FLAT : filter);
			if (firstLayout || i >= previousCount) {
				System.arraycopy(positions[i], 0, renderedPositions[i], 0, 3);
				setOpenAlPosition(sources[i],
					renderedPositions[i][0], renderedPositions[i][1],
					renderedPositions[i][2]);
				renderedOcclusionGains[i] = i < occlusionGains.length
					? occlusionGains[i] : 1.0f;
				renderedLateSendGains[i] = i < lateSendGains.length
					? lateSendGains[i] : 1.0f;
				appliedGains[i] = Float.NaN;
			}
		}
		float[] delays = layout.delays();
		for (int i = 0; i < count; i++) {
			double target = directDelayFramesFor(
				delays != null && i < delays.length ? delays[i] : 0.0f);
			if (firstLayout || i >= previousCount) {
				// Snap on allocation/restart: gliding from an unrelated
				// speaker's delay would sweep the direct sound for 150 ms.
				directDelayFrames[i] = target;
			}
			directTargetDelayFrames[i] = target;
		}
		appliedWetGain = Float.NaN;
		appliedWetPointCount = -1;
		if (firstLayout) {
			snapSourcePositions();
			lastGainUpdateNanos = 0L;
		}
		if (started && count > previousCount) {
			// Force the next applyPauseState() to play the newly allocated
			// direct/reflection sources.
			appliedPaused = !paused;
		}
		if (count != previousCount) {
			CinemaLog.info(CinemaLog.AUDIO,
				"direct sources {} -> {} (total budget: {} direct + {} reflection + {} wet)",
				previousCount, count, directSourceCount, reflectionSourceBudget,
				WET_SOURCES);
		}
		if (lateRirEnabled) {
			lateBus.setOutputCount(Math.min(directSourceCount,
				LateReflectionBus.MAX_OUTPUT_CHANNELS));
		}
		appliedLayoutVersion = version;
	}

	/**
	 * Keeps OpenAL source positions between the 20 Hz layout updates. Rotating
	 * the view changes every listener-relative source position at once; feeding
	 * those jumps directly to OpenAL is audible as zipper/tearing with HRTF.
	 *
	 * <p>Interpolating the three Cartesian axes independently is wrong for a
	 * fast turn: a 180-degree flick makes the straight line pass through the
	 * listener, so the source collapses to the centre and the inverse-distance
	 * gain spikes. Smooth the direction on the unit sphere and the radius
	 * separately instead, which keeps each source on its arc.
	 */
	private void updateSourcePositions() {
		long now = System.nanoTime();
		double metersPerBlock = AcousticScale.metersPerBlock();
		if (metersPerBlock != appliedMetersPerBlock) {
			appliedMetersPerBlock = metersPerBlock;
			snapSourcePositions();
			return;
		}
		if (lastPositionUpdateNanos == 0L) {
			lastPositionUpdateNanos = now;
			return;
		}
		double dt = (now - lastPositionUpdateNanos) / 1.0e9;
		lastPositionUpdateNanos = now;
		if (!(dt > 0.0) || dt > 0.25) {
			dt = 0.005;
		}
		double alpha = 1.0 - Math.exp(-dt / POSITION_SMOOTHING_SECONDS);
		// A stalled audio thread can leave a large dt; never let one update
		// jump more than a quarter of the remaining arc/radius.
		alpha = Math.min(0.25, alpha);
		float[][] target = appliedLayout.positions();
		for (int source = 0; source < directSourceCount; source++) {
			if (sources[source] == 0 || source >= target.length) {
				continue;
			}
			if (smoothPosition(renderedPositions[source], target[source], alpha)) {
				float[] position = renderedPositions[source];
				setOpenAlPosition(sources[source],
					position[0], position[1], position[2]);
			}
		}
		for (ReflectionSlot slot : reflectionSlots) {
			if (slot == null || slot.key.isEmpty()) {
				continue;
			}
			if (smoothPosition(slot.position, slot.targetPosition, alpha)) {
				setOpenAlPosition(slot.source, slot.position[0],
					slot.position[1], slot.position[2]);
			}
		}
		if (wetSourcesAllocated) {
			for (int channel = 0; channel < WET_SOURCES; channel++) {
				float[] position = channel < wetPointPositions.length
					? wetPointPositions[channel]
					: DEFAULT_WET_POSITION;
				setOpenAlPosition(wetSources[channel],
					position[0], position[1], position[2]);
			}
		}
	}

	/** Publishes a low-rate, immutable source snapshot for the debug overlay. */
	private void publishDebugSources() {
		if (!AvReceiverPlaybackManager.sourceDebugEnabled()) {
			return;
		}
		long now = System.currentTimeMillis();
		if (now - lastDebugSourceMillis < 200L) {
			return;
		}
		lastDebugSourceMillis = now;
		List<DebugSource> next = new ArrayList<>(
			directSourceCount + reflectionSourceBudget);
		int[] mappings = appliedLayout.channels();
		for (int index = 0; index < directSourceCount; index++) {
			if (sources[index] == 0) {
				continue;
			}
			int channel = index < mappings.length ? mappings[index] : -1;
			float[] position = renderedPositions[index];
			next.add(new DebugSource("direct:" + channel + ":" + index,
				channel, 0, true,
				new float[]{position[0], position[1], position[2]},
				directTargets[index]));
		}
		for (ReflectionSlot slot : reflectionSlots) {
			if (slot == null || slot.source == 0 || slot.key.isEmpty()) {
				continue;
			}
			next.add(new DebugSource(slot.key, slot.channel, 0, false,
				new float[]{slot.position[0], slot.position[1],
					slot.position[2]}, slot.nextTarget));
		}
		debugSources = List.copyOf(next);
	}

	/**
	 * Smooths one listener-relative source on its arc/radius. Returns true when
	 * the rendered position moved enough to be worth sending to OpenAL.
	 */
	private boolean smoothPosition(float[] current, float[] destination,
								   double alpha) {
		double cx = current[0];
		double cy = current[1];
		double cz = current[2];
		double dx = destination[0];
		double dy = destination[1];
		double dz = destination[2];
		double currentRadius = Math.sqrt(cx * cx + cy * cy + cz * cz);
		double targetRadius = Math.sqrt(dx * dx + dy * dy + dz * dz);
		double x;
		double y;
		double z;
		if (currentRadius < 1.0e-6 || targetRadius < 1.0e-6) {
			x = cx + (dx - cx) * alpha;
			y = cy + (dy - cy) * alpha;
			z = cz + (dz - cz) * alpha;
		} else {
			slerpDirection(cx / currentRadius, cy / currentRadius, cz / currentRadius,
				dx / targetRadius, dy / targetRadius, dz / targetRadius, alpha,
				slerpScratch);
			double radius = currentRadius + (targetRadius - currentRadius) * alpha;
			x = slerpScratch[0] * radius;
			y = slerpScratch[1] * radius;
			z = slerpScratch[2] * radius;
		}
		boolean moved = Math.abs(x - cx) > 1.0e-5
			|| Math.abs(y - cy) > 1.0e-5
			|| Math.abs(z - cz) > 1.0e-5;
		current[0] = (float) x;
		current[1] = (float) y;
		current[2] = (float) z;
		return moved;
	}

	/**
	 * Spherical linear interpolation between two unit vectors. The antipodal
	 * case has no unique great circle; pick the one around the world-up axis
	 * so a 180-degree view flip sweeps horizontally instead of through the
	 * listener.
	 */
	private static void slerpDirection(double ux, double uy, double uz,
									   double vx, double vy, double vz,
									   double t, double[] out) {
		double dot = ux * vx + uy * vy + uz * vz;
		dot = Math.max(-1.0, Math.min(1.0, dot));
		if (dot > 0.999999) {
			double x = ux + (vx - ux) * t;
			double y = uy + (vy - uy) * t;
			double z = uz + (vz - uz) * t;
			double length = Math.sqrt(x * x + y * y + z * z);
			if (length < 1.0e-9) {
				out[0] = ux;
				out[1] = uy;
				out[2] = uz;
			} else {
				out[0] = x / length;
				out[1] = y / length;
				out[2] = z / length;
			}
			return;
		}
		if (dot < -0.999999) {
			// axis = normalize(world up - u * (u . world up))
			double ax = -ux * uy;
			double ay = 1.0 - uy * uy;
			double az = -uz * uy;
			double length = Math.sqrt(ax * ax + ay * ay + az * az);
			if (length < 1.0e-6) {
				// u is vertical; use world X as the fallback reference.
				ax = 1.0 - ux * ux;
				ay = -uy * ux;
				az = -uz * ux;
				length = Math.sqrt(ax * ax + ay * ay + az * az);
				if (length < 1.0e-6) {
					out[0] = ux;
					out[1] = uy;
					out[2] = uz;
					return;
				}
			}
			ax /= length;
			ay /= length;
			az /= length;
			double angle = t * Math.PI;
			double cos = Math.cos(angle);
			double sin = Math.sin(angle);
			// Rodrigues rotation around an axis perpendicular to u.
			out[0] = ux * cos + (ay * uz - az * uy) * sin;
			out[1] = uy * cos + (az * ux - ax * uz) * sin;
			out[2] = uz * cos + (ax * uy - ay * ux) * sin;
			return;
		}
		double theta = Math.acos(dot);
		double sinTheta = Math.sin(theta);
		double a = Math.sin((1.0 - t) * theta) / sinTheta;
		double b = Math.sin(t * theta) / sinTheta;
		out[0] = ux * a + vx * b;
		out[1] = uy * a + vy * b;
		out[2] = uz * a + vz * b;
	}

	private void snapSourcePositions() {
		float[][] target = appliedLayout.positions();
		for (int source = 0; source < directSourceCount; source++) {
			if (sources[source] == 0 || source >= target.length) {
				continue;
			}
			System.arraycopy(target[source], 0, renderedPositions[source], 0, 3);
			float[] position = renderedPositions[source];
			setOpenAlPosition(sources[source],
				position[0], position[1], position[2]);
		}
		if (wetSourcesAllocated) {
			for (int channel = 0; channel < WET_SOURCES; channel++) {
				float[] position = channel < wetPointPositions.length
					? wetPointPositions[channel]
					: DEFAULT_WET_POSITION;
				setOpenAlPosition(wetSources[channel],
					position[0], position[1], position[2]);
			}
		}
		for (ReflectionSlot slot : reflectionSlots) {
			if (slot == null || slot.key.isEmpty()) {
				continue;
			}
			System.arraycopy(slot.targetPosition, 0, slot.position, 0, 3);
			setOpenAlPosition(slot.source, slot.position[0], slot.position[1],
				slot.position[2]);
		}
		lastPositionUpdateNanos = System.nanoTime();
	}

	/**
	 * Internal source positions are in blocks; OpenAL listener/source positions
	 * are metres. Distance attenuation is computed in Java with the same
	 * conversion, so this keeps HRTF/near-field geometry consistent with the
	 * acoustic model without changing the block-based smoothing state.
	 */
	private static void setOpenAlPosition(int source, float x, float y, float z) {
		alSource3f(source, AL_POSITION,
			(float) AcousticScale.blocksToMeters(x),
			(float) AcousticScale.blocksToMeters(y),
			(float) AcousticScale.blocksToMeters(z));
	}

	/**
	 * Applies receiver volume, speaker trim/on-axis gain, the Java
	 * inverse-distance law, the smoothed occlusion gain and the output limiter.
	 * OpenAL's own distance model is AL_NONE, so this is the only distance
	 * attenuation in the chain.
	 *
	 * <p>The limiter needs the un-limited mix, so this method first computes
	 * every source target and the per-channel worst-case peak, then derives one
	 * global gain and applies it to all three source pools.
	 */
	private void applyChannelGains() {
		long now = System.nanoTime();
		if (lastGainUpdateNanos == 0L) {
			lastGainUpdateNanos = now;
		}
		double dt = (now - lastGainUpdateNanos) / 1.0e9;
		lastGainUpdateNanos = now;
		if (!(dt > 0.0) || dt > 0.25) {
			dt = 0.005;
		}
		double alpha = Math.min(0.25,
			1.0 - Math.exp(-dt / GAIN_SMOOTHING_SECONDS));
		// Keep the fixed base gain and the receiver volume separate: the
		// limiter normalizes the scene at the fixed gain, then volume/mute is
		// applied after it, so turning the knob down always turns the output
		// down instead of making the limiter compensate.
		float fixedGain = BASE_GAIN;
		float volume = masterMuted ? 0.0f : masterGain;
		if (!Float.isFinite(volume)) {
			volume = 0.0f;
		}
		float[] gains = appliedLayout.gains();
		float[] lateSendGains = appliedLayout.lateSendGains();
		float[] occlusionGains = appliedLayout.occlusionGains();
		int[] mappings = appliedLayout.channels();
		Arrays.fill(predictedPeaks, 0.0f);
		for (int i = 0; i < directSourceCount; i++) {
			if (sources[i] == 0 || i >= mappings.length) {
				continue;
			}
			float occlusionTarget = i < occlusionGains.length
				? occlusionGains[i] : 1.0f;
			renderedOcclusionGains[i] += (occlusionTarget - renderedOcclusionGains[i])
				* (float) alpha;
			float lateSendTarget = i < lateSendGains.length
				? lateSendGains[i] : 1.0f;
			renderedLateSendGains[i] += (lateSendTarget - renderedLateSendGains[i])
				* (float) alpha;
			float[] position = renderedPositions[i];
			double radius = Math.sqrt(position[0] * position[0]
				+ position[1] * position[1] + position[2] * position[2]);
			double distanceGain = 1.0
				/ Math.max(AirAbsorption.REFERENCE_DISTANCE_METERS,
					AcousticScale.blocksToMeters(radius));
			float gain = i < gains.length ? gains[i] : 1.0f;
			float sourceGain = (float) (gain * distanceGain
				* renderedOcclusionGains[i]);
			if (!Float.isFinite(sourceGain)) {
				sourceGain = 0.0f;
			}
			renderedChannelGains[i] = sourceGain;
			renderedDistanceGains[i] = (float) distanceGain;
			directTargets[i] = fixedGain * sourceGain;
			if (!Float.isFinite(directTargets[i])) {
				directTargets[i] = 0.0f;
			}
			int channel = mappings[i];
			predictedPeaks[channel] += directPeak(i) * directTargets[i];
		}
		// Reflection taps already carry their own 1/max(L,1), material,
		// speaker trim and on-axis EQ in targetGain. Only the fixed base gain
		// is added here; the receiver volume is applied after the limiter.
		// Applying the direct-path distance gain again would double-attenuate
		// every tap.
		for (ReflectionSlot slot : reflectionSlots) {
			if (slot == null) {
				continue;
			}
			if (slot.key.isEmpty()) {
				slot.nextTarget = 0.0f;
				continue;
			}
			slot.gain += (slot.targetGain - slot.gain) * (float) alpha;
			slot.nextTarget = fixedGain * slot.gain;
			if (!Float.isFinite(slot.nextTarget)) {
				slot.nextTarget = 0.0f;
			}
			predictedPeaks[slot.channel] += slot.peak() * slot.nextTarget;
		}
		// The send carries speaker trim/distance/occlusion but not the fixed
		// base or the receiver volume. Both are applied through the wet source
		// AL_GAIN after the limiter, so volume/mute also affect already queued
		// blocks on the next mixer update. There is no user late trim: the wet
		// level comes from room calibration. AL_MAX_GAIN stays raised to 64 for
		// the extended receiver range.
		LateReflectionSettings settings = lateSettings;
		float lateGain = settings.enabled()
			? (float) Math.pow(10.0, settings.wetGainDb() / 20.0) : 0.0f;
		wetTrimGain += (lateGain - wetTrimGain) * (float) alpha;
		if (!Float.isFinite(wetTrimGain)) {
			wetTrimGain = 0.0f;
		}
		float wetTarget = fixedGain * wetTrimGain;
		if (!Float.isFinite(wetTarget)) {
			wetTarget = 0.0f;
		}
		wetNextTarget = wetTarget;
		float wetPeakSum = 0.0f;
		for (int channel = 0; channel < WET_SOURCES; channel++) {
			wetPeakSum += wetPeak(channel) * wetNextTarget;
		}
		float predictedPeak = wetPeakSum;
		for (float peak : predictedPeaks) {
			predictedPeak = Math.max(predictedPeak, peak + wetPeakSum);
		}
		// Above unity the receiver boost still has to fit under the ceiling.
		// Below unity the limiter works on the fixed-gain scene so the knob
		// remains a real volume control instead of a constant-loudness pad.
		float limiterPeak = predictedPeak * Math.max(1.0f, volume);
		limiterGain = OutputLimiter.advance(limiterGain,
			OutputLimiter.targetGain(limiterPeak, limiterCeilingDb,
				limiterEnabled), dt, limiterReleaseSeconds);
		boolean limiterChanged = Float.isNaN(appliedLimiterGain)
			|| Math.abs(limiterGain - appliedLimiterGain) >= 0.0001f;
		float limiter = limiterGain;
		for (int i = 0; i < directSourceCount; i++) {
			if (sources[i] == 0) {
				continue;
			}
			float target = directTargets[i] * volume * limiter;
			if (!Float.isFinite(target)) {
				target = 0.0f;
			}
			if (limiterChanged || Float.isNaN(appliedGains[i])
				|| Math.abs(target - appliedGains[i]) >= 0.0005f) {
				appliedGains[i] = target;
				alSourcef(sources[i], AL_GAIN, target);
			}
		}
		for (ReflectionSlot slot : reflectionSlots) {
			if (slot == null) {
				continue;
			}
			float target = slot.nextTarget * volume * limiter;
			if (!Float.isFinite(target)) {
				target = 0.0f;
			}
			if (limiterChanged || Float.isNaN(slot.appliedGain)
				|| Math.abs(target - slot.appliedGain) >= 0.0005f) {
				slot.appliedGain = target;
				alSourcef(slot.source, AL_GAIN, target);
			}
		}
		float wetApplied = wetNextTarget * volume * limiter;
		if (!Float.isFinite(wetApplied)) {
			wetApplied = 0.0f;
		}
		float matrixApplied = settings.enabled()
			? lateMatrixTrim(settings.lateMatrixGainDb()) : 0.0f;
		appliedLateMatrixGain = Float.isFinite(matrixApplied)
			? matrixApplied : 0.0f;
		boolean wetGainActive = wetSourcesAllocated || lateRirEnabled;
		if (wetGainActive && (limiterChanged || Float.isNaN(appliedWetGain)
			|| wetPointCount != appliedWetPointCount
			|| Math.abs(wetApplied - appliedWetGain) >= 0.0005f)) {
			appliedWetGain = wetApplied;
			appliedWetPointCount = wetPointCount;
			if (wetSourcesAllocated) {
				for (int channel = 0; channel < WET_SOURCES; channel++) {
					alSourcef(wetSources[channel], AL_GAIN,
						channel < wetPointCount ? wetApplied : 0.0f);
				}
			}
		}
		appliedLimiterGain = limiter;
	}

	private float directPeak(int source) {
		float peak = 0.0f;
		for (float value : directPeakHistory[source]) {
			if (value > peak) {
				peak = value;
			}
		}
		return peak;
	}

	private float wetPeak(int channel) {
		float peak = 0.0f;
		for (float value : wetPeakHistory[channel]) {
			if (value > peak) {
				peak = value;
			}
		}
		return peak;
	}

	private void clearPeakHistory() {
		for (float[] history : directPeakHistory) {
			Arrays.fill(history, 0.0f);
		}
		for (float[] history : wetPeakHistory) {
			Arrays.fill(history, 0.0f);
		}
		directPeakIndex = 0;
		wetPeakIndex = 0;
		for (ReflectionSlot slot : reflectionSlots) {
			if (slot != null) {
				slot.clearPeaks();
			}
		}
		limiterGain = 1.0f;
		appliedLimiterGain = Float.NaN;
	}

	private void resetLateReflection() {
		int version = lateSettingsVersion.get();
		lateBus.clear();
		appliedLateReflectionVersion = -1;
		appliedWetLayoutVersion = -1;
		appliedLateSettingsVersion = version;
		wetTrimGain = 0.0f;
		appliedWetGain = Float.NaN;
		appliedWetPointCount = -1;
		for (float[] history : wetPeakHistory) {
			Arrays.fill(history, 0.0f);
		}
		wetPeakIndex = 0;
		java.util.Arrays.fill(wetLfeState1, 0.0);
		java.util.Arrays.fill(wetLfeState2, 0.0);
	}

	private void applyLateReflectionSettings() {
		int version = lateSettingsVersion.get();
		boolean enabled = lateSettings.enabled();
		if (lateRirEnabled && wetSourcesAllocated) {
			releaseWetSources();
			resizeReflectionPool(
				computeReflectionSourceBudget(directSourceCount, 0));
		}
		if (enabled && !lateRirEnabled && !wetSourcesAllocated) {
			// Shrink the reflection pool before allocating the wet sources so
			// the combined source count never exceeds the hard budget.
			resizeReflectionPool(computeReflectionSourceBudget(
				directSourceCount, WET_SOURCES));
			setupWetSources();
		} else if (!enabled && wetSourcesAllocated) {
			releaseWetSources();
			resizeReflectionPool(
				computeReflectionSourceBudget(directSourceCount, 0));
		}
		appliedLateSettingsVersion = version;
	}

	private void applyWetLayout() {
		int version = wetLayoutVersion.get();
		if (version == appliedWetLayoutVersion) {
			return;
		}
		WetState next = wetLayout;
		wetPointCount = next.count();
		wetPointPositions = next.positions();
		if (!java.util.Arrays.equals(wetLfeIndices, next.lfe())) {
			java.util.Arrays.fill(wetLfeState1, 0.0);
			java.util.Arrays.fill(wetLfeState2, 0.0);
		}
		wetLfeIndices = next.lfe();
		java.util.Arrays.fill(wetLfeMask, false);
		for (int index : wetLfeIndices) {
			if (index >= 0 && index < wetLfeMask.length) {
				wetLfeMask[index] = true;
			}
		}
		appliedWetLayoutVersion = version;
	}

	/**
	 * Creates the late-RIR worker. Called from the client thread (setters or
	 * runtime toggle), never from the audio thread.
	 */
	private LateRirPath ensureLateRirPathOnClient() {
		LateRirPath path = lateRirPath;
		if (path == null) {
			path = new LateRirPath(SAMPLE_RATE, BLOCK_FRAMES,
				LateReflectionBus.MAX_OUTPUT_CHANNELS,
				LATE_RIR_FRAMES_SECONDS);
			lateRirPath = path;
			CinemaLog.info(CinemaLog.AUDIO,
				"late RIR path created: {} outputs, {} frames",
				LateReflectionBus.MAX_OUTPUT_CHANNELS,
				Math.round(LATE_RIR_FRAMES_SECONDS * SAMPLE_RATE));
		}
		return path;
	}

	private void prepareLateRirPathIfEnabled() {
		if (!lateRirEnabled) {
			return;
		}
		if (lateSettings.enabled() || lateRirPath != null) {
			ensureLateRirPathOnClient();
		}
	}

	/** Latest R1 direct RIR, or null when the path is not built. */
	public SpatialRir exportDirectRir() {
		RirDirectPath path = rirDirectPath;
		return path == null ? null : path.lastRir();
	}

	/** Latest R2 late 6 x N matrix, or null when no bake has completed. */
	public LegacyTapBaker.BakedMatrix exportLateMatrix() {
		LateRirPath path = lateRirPath;
		return path == null ? null : path.lastMatrix();
	}

	/** Dumps the latest late tap list + EDR profile for offline rebuilding. */
	public String dumpLateRir(String label) {
		LateRirPath path = lateRirPath;
		if (path == null) {
			return null;
		}
		java.nio.file.Path dumped = path.dumpLast(label);
		return dumped == null ? null : dumped.toString();
	}

	/** Latest R3 low RIR, or null when no low bundle is loaded. */
	public SpatialRir exportLowRir() {
		LowFrequencyPath path = lowFrequencyPath;
		return path == null ? null : path.lastRir();
	}

	public int exportLowGlobalShift() {
		LowFrequencyPath path = lowFrequencyPath;
		return path == null ? 0 : path.globalShift();
	}

	private void applyLateReflectionTaps() {
		int version = lateReflectionVersion.get();
		if (version == appliedLateReflectionVersion) {
			return;
		}
		TapState taps = lateTaps;
		LateReflectionBus.PreparedTaps preparedBus = preparedLateBusTaps;
		if (lateRirEnabled) {
			lateBus.setOutputCount(Math.min(directSourceCount,
				LateReflectionBus.MAX_OUTPUT_CHANNELS));
		}
		if (preparedBus != null) {
			lateBus.applyPreparedTaps(preparedBus);
		}
		if (lateRirEnabled) {
			LateRirPath path = lateRirPath;
			LateRirPath.PreparedRequest request = preparedLateRequest;
			if (path != null && request != null) {
				path.requestPrepared(request);
			}
		}
		appliedLateReflectionVersion = version;
	}

	private void pump() {
		if (!ensureCinemaContext()) {
			return;
		}
		if (rirResetRequested) {
			rirResetRequested = false;
			RirDirectPath path = rirDirectPath;
			if (path != null) {
				path.reset();
			}
		}
		if (applyPendingReset()) {
			return;
		}
		if (appliedRirEnabled != rirEngineEnabled) {
			appliedRirEnabled = rirEngineEnabled;
			appliedLayoutVersion = -1;
			RirDirectPath path = rirDirectPath;
			if (path != null) {
				path.reset();
			}
			for (int i = 0; i < directSourceCount; i++) {
				firBackend.reset(i);
			}
		}
		if (appliedLateRirEnabled != lateRirEnabled) {
			appliedLateRirEnabled = lateRirEnabled;
			appliedLateSettingsVersion = -1;
			appliedLateReflectionVersion = -1;
			lateBus.clear();
			if (lateRirEnabled) {
				lateBus.setOutputCount(Math.min(directSourceCount,
					LateReflectionBus.MAX_OUTPUT_CHANNELS));
			}
		}
		if (appliedLayoutVersion != layoutVersion.get()) {
			applyChannelLayout();
		}
		if (appliedReflectionVersion != reflectionVersion.get()) {
			applyReflectionTargets();
		}
		if (appliedLateSettingsVersion != lateSettingsVersion.get()) {
			applyLateReflectionSettings();
		}
		if (appliedWetLayoutVersion != wetLayoutVersion.get()) {
			applyWetLayout();
		}
		if (appliedLateReflectionVersion != lateReflectionVersion.get()) {
			applyLateReflectionTaps();
		}
		updateSourcePositions();
		publishDebugSources();
		reclaimProcessed();
		if (pendingChunk == null) {
			pendingChunk = input.poll();
			pendingFrameOffset = 0;
		}
		while (pendingChunk != null && allSpeakersFree() && allReflectionsFree()
			&& allWetSourcesFree()) {
			int totalFrames = pendingChunk.samples().length / CHANNELS;
			int frames = Math.min(BLOCK_FRAMES, totalFrames - pendingFrameOffset);
			if (frames <= 0) {
				pendingChunk = input.poll();
				pendingFrameOffset = 0;
				continue;
			}
			queueBlock(pendingChunk, pendingFrameOffset, frames);
			pendingFrameOffset += frames;
			if (pendingFrameOffset >= totalFrames) {
				pendingChunk = input.poll();
				pendingFrameOffset = 0;
			}
		}
		// Run after queueing so the limiter sees the peaks of the blocks that
		// were just queued. The queue is still several blocks deep, so a gain
		// reduction here applies before those blocks reach the mixer.
		applyChannelGains();
		if (!started && startRequested && masterQueue.size() >= 2) {
			startAll();
		}
		if (started) {
			applyPauseState();
			updateClock();
		}
	}

	private boolean allSpeakersFree() {
		for (int i = 0; i < directSourceCount; i++) {
			if (sources[i] != 0 && freeBuffers[i].isEmpty()) {
				return false;
			}
		}
		return true;
	}

	private boolean allReflectionsFree() {
		for (ReflectionSlot slot : reflectionSlots) {
			if (slot != null && slot.freeBuffers.isEmpty()) {
				return false;
			}
		}
		return true;
	}

	private boolean allWetSourcesFree() {
		if (!wetSourcesAllocated) {
			return true;
		}
		for (Deque<Integer> free : wetFreeBuffers) {
			if (free.isEmpty()) {
				return false;
			}
		}
		return true;
	}

	private void queueBlock(AudioChunk chunk, int frameOffset, int frames) {
		float[] samples = chunk.samples();
		if (frames > BLOCK_FRAMES) {
			throw new IllegalStateException("block too large: " + frames);
		}
		boolean rirDirect = rirEngineEnabled && rirDirectPath != null
			&& rirDirectPath.channels() >= directSourceCount;
		// Reflection taps read the raw source channel before direct-path
		// directivity, air absorption and occlusion are applied. Copy it into
		// the delay ring before any direct processing mutates the scratch.
		writeRawHistory(samples, frameOffset, frames);
		boolean latePhysical = lateRirEnabled && lateSettings.enabled()
			&& directSourceCount > 0;
		boolean lateActive = (wetSourcesAllocated || latePhysical)
			&& lateSettings.enabled();
		if (lateActive) {
			// The geometric bus reads the raw interleaved 5.1 source channels
			// directly, before the direct-path FIR. Each tap already carries its
			// path gain, speaker trim and reflection-FIR level from the client
			// thread; the bus only adds delay, gain and damping.
			for (int channel = 0; channel < LateReflectionBus.CHANNELS; channel++) {
				float[] busInput = lateBusInput[channel];
				for (int i = 0; i < frames; i++) {
					busInput[i] = samples[(frameOffset + i) * CHANNELS + channel];
				}
			}
		}
		int[] mappings = appliedLayout.channels();
		long startFrame = rawHistoryWriteFrame - frames;
		double source0DirectDelaySeconds = 0.0;
		// Phase A: fill every direct input and queue it with the backend. The
		// CUDA backend copies the input, so the shared scratch can be reused.
		firBackend.beginBlock(frames);
		for (int source = 0; source < directSourceCount; source++) {
			if (sources[source] == 0 || source >= mappings.length) {
				if (rirDirect) {
					Arrays.fill(rirDirectInput[source], 0, frames, 0.0f);
				}
				continue;
			}
			int channel = mappings[source];
			// Direct propagation delay: read the raw ring at the speaker's
			// flight-time offset instead of the current block. The offset is
			// relative to the nearest selected speaker, so the earliest direct
			// sound still lands on the media clock. Glide within the block to
			// keep the read pointer continuous when the listener moves.
			double startDelay = directDelayFrames[source];
			double endDelay = startDelay
				+ (directTargetDelayFrames[source] - startDelay)
					* delaySmoothing(frames);
			directDelayFrames[source] = endDelay;
			if (source == 0) {
				source0DirectDelaySeconds =
					(startDelay + endDelay) * 0.5 / SAMPLE_RATE;
			}
			float[] input = rirDirect ? rirDirectInput[source]
				: directInputScratch;
			for (int i = 0; i < frames; i++) {
				double delay = startDelay
					+ (endDelay - startDelay) * ((i + 1.0) / frames);
				input[i] = rawSample(channel, startFrame + i - delay);
			}
			if (!rirDirect) {
				firBackend.process(source, input, 0, frames,
					directOutputScratch[source]);
			}
		}
		for (ReflectionSlot slot : reflectionSlots) {
			if (slot != null) {
				fillReflectionInput(slot, frames);
			}
		}
		// Phase B: one batch for direct + reflection (one CUDA launch).
		firBackend.endBlock();
		if (rirDirect) {
			rirDirectPath.process(rirDirectInput, frames, rirDirectOutput);
		}
		LowFrequencyPath lowPath = lowFrequencyPath;
		boolean lowActive = r3LowEnabled && lowPath != null
			&& lowPath.channels() == directSourceCount
			&& lowPath.hasKernel() && directSourceCount > 0;
		if (lowActive) {
			ensureR3Paths(directSourceCount);
			for (int source = 0; source < directSourceCount; source++) {
				if (sources[source] == 0 || source >= mappings.length) {
					Arrays.fill(lowInput[source], 0, frames, 0.0f);
					directMatrix[source] = r3Silence;
					continue;
				}
				int channel = mappings[source];
				for (int i = 0; i < frames; i++) {
					lowInput[source][i] = rawSample(channel, startFrame + i);
				}
				directMatrix[source] = rirDirect ? rirDirectOutput[source]
					: directOutputScratch[source];
			}
			lowPath.processBlock(lowInput, frames, lowOutput);
			// The ARD RIR is a modal low-frequency response, not a brick-wall
			// low-pass. Apply the same LR4 low branch so the low path and the
			// high-passed direct path meet at 521 Hz with matching slopes.
			lowPathCrossover.split(lowOutput, frames, lowFiltered, lowDiscard);
			directCrossover.split(directMatrix, frames, directLowScratch,
				directHigh);
			float lowGain = r3LowGain * lowCalibrationGain;
			for (int source = 0; source < directSourceCount; source++) {
				if (sources[source] == 0 || source >= mappings.length) {
					continue;
				}
				float[] output = rirDirect ? rirDirectOutput[source]
					: directOutputScratch[source];
				System.arraycopy(directHigh[source], 0, output, 0, frames);
				float distanceCancel = 1.0f / Math.max(1.0e-6f,
					renderedDistanceGains[source]);
				for (int i = 0; i < frames; i++) {
					output[i] += lowFiltered[source][i] * lowGain
						* distanceCancel;
				}
			}
		}
		if (latePhysical) {
			LateRirPath path = lateRirPath;
			boolean processed = false;
			if (path != null && path.ready()) {
				long lateStart = System.nanoTime();
				processed = path.processBlock(lateBusInput, frames,
					lateRirOutput);
				recordLateDsp(lateStart);
			}
			float[][] lateForMix;
			if (processed) {
				lateForMix = lateRirOutput;
			} else {
				long lateStart = System.nanoTime();
				lateBus.process(lateBusInput, frames, lateBusOutput);
				recordLateDsp(lateStart);
				lateForMix = lateBusOutput;
			}
			if (lowActive) {
				selectLateMatrixRows(directSourceCount, sources, mappings,
					lateForMix, lateMatrix, r3Silence);
				lateCrossover.split(lateMatrix, frames, lateLowScratch,
					lateHigh);
				lateForMix = lateHigh;
			}
			mixLate(lateForMix, frames, mappings);
		}
		// Phase C: direct outputs are now valid; peak and upload them.
		for (int source = 0; source < directSourceCount; source++) {
			if (sources[source] == 0 || source >= mappings.length) {
				continue;
			}
			float[] output = rirDirect ? rirDirectOutput[source]
				: directOutputScratch[source];
			directPeakHistory[source][directPeakIndex] =
				OutputLimiter.blockPeak(output, frames, !float32Buffers);
			int buffer = freeBuffers[source].removeFirst();
			if (float32Buffers) {
				FloatBuffer mono = monoFloatBuffers[source];
				putFiniteSamples(mono, output, frames);
				alBufferData(buffer, EXTFloat32.AL_FORMAT_MONO_FLOAT32, mono, SAMPLE_RATE);
			} else {
				ShortBuffer mono = monoShortBuffers[source];
				mono.clear();
				for (int i = 0; i < frames; i++) {
					float value = output[i];
					if (!Float.isFinite(value)) {
						value = 0.0f;
					}
					value = Math.max(-1.0f, Math.min(1.0f, value));
					mono.put((short) Math.round(value * 32767.0f));
				}
				mono.flip();
				alBufferData(buffer, AL_FORMAT_MONO16, mono, SAMPLE_RATE);
			}
			alSourceQueueBuffers(sources[source], buffer);
			ensureSourcePlaying(sources[source]);
		}
		directPeakIndex = (directPeakIndex + 1) % BUFFER_COUNT;
		// Phase D: reflection outputs are now valid; envelope, peak and upload.
		for (ReflectionSlot slot : reflectionSlots) {
			if (slot != null) {
				consumeReflectionOutput(slot, frames);
			}
		}
		if (lateActive && !latePhysical) {
			long lateStart = System.nanoTime();
			lateBus.process(lateBusInput, frames, lateBusOutput);
			recordLateDsp(lateStart);
			for (int channel = 0; channel < WET_SOURCES; channel++) {
				float[] wet = channel < wetPointCount
					? lateBusOutput[channel] : silenceScratch;
				if (channel < wetLfeMask.length && wetLfeMask[channel]) {
					wet = lowPassLfe(channel, wet, frames);
				}
				wetPeakHistory[channel][wetPeakIndex] =
					OutputLimiter.blockPeak(wet, frames, !float32Buffers);
				int buffer = wetFreeBuffers[channel].removeFirst();
				uploadSamples(buffer, wet, frames);
				alSourceQueueBuffers(wetSources[channel], buffer);
				// Wet sources are created lazily when the late bus is enabled
				// during playback; queuing a buffer does not start them.
				if (started && !paused
					&& alGetSourcei(wetSources[channel], AL_SOURCE_STATE)
						!= AL_PLAYING) {
					alSourcePlay(wetSources[channel]);
				}
			}
			wetPeakIndex = (wetPeakIndex + 1) % BUFFER_COUNT;
		}
		double start = chunk.startPtsSeconds() + frameOffset / (double) SAMPLE_RATE;
		double duration = frames / (double) SAMPLE_RATE;
		masterQueue.addLast(new ChunkMeta(start, duration,
			source0DirectDelaySeconds));
		lastEndPts = start + duration;
		checkError("queueBlock");
	}

	private void ensureR3Paths(int count) {
		if (count <= 0) {
			return;
		}
		if (r3PathChannels == count && directCrossover != null) {
			return;
		}
		r3PathChannels = count;
		directCrossover = r3DirectCrossovers[count];
		directCrossover.reset();
		lateCrossover = r3LateCrossovers[count];
		lateCrossover.reset();
		lowPathCrossover = r3LowCrossovers[count];
		lowPathCrossover.reset();
		directMatrix = r3DirectMatrix;
		directHigh = r3DirectHigh;
		directLowScratch = r3DirectLowScratch;
		lowFiltered = r3LowFiltered;
		lowDiscard = r3LowDiscard;
		lateMatrix = r3LateMatrix;
		lateHigh = r3LateHigh;
		lateLowScratch = r3LateLowScratch;
		lowInput = r3LowInput;
		lowOutput = r3LowOutput;
		r3Silence = r3SilenceScratch;
	}

	/**
	 * Copies the supported physical late rows into the R3 crossover input.
	 * Sources beyond the late bus capacity or with no speaker mapping get
	 * silence instead of an out-of-bounds row.
	 */
	static void selectLateMatrixRows(int directSourceCount, int[] sources,
									 int[] mappings, float[][] lateForMix,
									 float[][] lateMatrix, float[] silence) {
		int lateRows = Math.min(lateForMix.length,
			LateReflectionBus.MAX_OUTPUT_CHANNELS);
		for (int source = 0; source < directSourceCount; source++) {
			boolean active = sources[source] != 0
				&& source < mappings.length
				&& mappings[source] >= 0 && mappings[source] < CHANNELS
				&& source < lateRows;
			lateMatrix[source] = active ? lateForMix[source] : silence;
		}
	}

	/** Mixes physical late outputs into the direct speaker buffers. */
	private void mixLate(float[][] lateOutput, int frames, int[] mappings) {
		boolean rirDirect = rirEngineEnabled && rirDirectPath != null
			&& rirDirectPath.channels() >= directSourceCount;
		int lateOutputs = Math.min(directSourceCount,
			Math.min(lateOutput.length, LateReflectionBus.MAX_OUTPUT_CHANNELS));
		for (int source = 0; source < lateOutputs; source++) {
			if (sources[source] == 0 || source >= mappings.length) {
				continue;
			}
			// The buffer is uploaded before AL_GAIN is applied. Use the
			// pre-volume direct target as the denominator so the matrix keeps
			// its calibration relative to the direct path, while the fixed
			// base, receiver volume and limiter still reach it through the
			// source AL_GAIN. Dividing by appliedGains used to cancel the
			// receiver volume for the whole late path.
			float directTarget = source < directTargets.length
				? directTargets[source] : 0.0f;
			// The unified matrix bake already carries its own level; only the
			// legacy discrete bus uses the wetGainDb trim. The matrix absolute
			// gain is split out of the direct-source AL_GAIN so the late level
			// does not follow direct distance, channel gain or occlusion.
			float absoluteGain = lateMatrixAbsoluteGain(appliedLateMatrixGain);
			float scale = lateMatrixMixScale(directTarget, absoluteGain);
			if (scale <= 0.0f) {
				continue;
			}
			float[] direct = rirDirect ? rirDirectOutput[source]
				: directOutputScratch[source];
			float[] late = lateOutput[source];
			if (mappings[source] == 3) {
				late = lowPassLateLfe(source, late, frames);
			}
			for (int i = 0; i < frames; i++) {
				direct[i] += late[i] * scale;
			}
		}
	}

	/** Appends one deinterleaved block to the raw-channel delay ring. */
	private void writeRawHistory(float[] samples, int frameOffset, int frames) {
		if (rawHistoryWriteFrame == Long.MIN_VALUE) {
			rawHistoryWriteFrame = 0L;
		}
		int writeIndex = (int) (rawHistoryWriteFrame & RAW_HISTORY_MASK);
		for (int channel = 0; channel < CHANNELS; channel++) {
			float[] history = rawHistory[channel];
			int index = writeIndex;
			for (int i = 0; i < frames; i++) {
				history[index] = samples[(frameOffset + i) * CHANNELS + channel];
				index = (index + 1) & RAW_HISTORY_MASK;
			}
		}
		rawHistoryWriteFrame += frames;
	}

	/**
	 * Linear-interpolated read from the raw ring. Frames before the media
	 * start or older than the ring are silence; a read at the write head is
	 * clamped to the newest sample.
	 */
	private float rawSample(int channel, double position) {
		if (rawHistoryWriteFrame == Long.MIN_VALUE || !Double.isFinite(position)) {
			return 0.0f;
		}
		long floor = (long) Math.floor(position);
		if (floor < 0 || floor < rawHistoryWriteFrame - RAW_HISTORY_FRAMES) {
			return 0.0f;
		}
		float[] history = rawHistory[channel];
		if (floor >= rawHistoryWriteFrame) {
			return history[(int) ((rawHistoryWriteFrame - 1) & RAW_HISTORY_MASK)];
		}
		float first = history[(int) (floor & RAW_HISTORY_MASK)];
		double fraction = position - floor;
		if (fraction <= 0.0) {
			return first;
		}
		long next = floor + 1;
		float second = next < rawHistoryWriteFrame
			? history[(int) (next & RAW_HISTORY_MASK)] : first;
		return (float) (first + (second - first) * fraction);
	}

	/**
	 * Feeds one block to one reflection slot. Every slot receives exactly one
	 * buffer per direct block, including idle slots (silence), so all sources
	 * keep the same queue depth and media-time alignment. The tap delay is
	 * read from the raw ring; the per-tap FIR carries the full reflection
	 * frequency shape: on-axis/directivity, air absorption, material reflection,
	 * occlusion low-pass; first-order reflections remain full-band.
	 */
	/**
	 * LFE wet send: keep the subwoofer feed low-frequency only. The late bus
	 * itself is full-band, so this dedicated point gets a 2nd-order low-pass
	 * before it reaches the wet source.
	 */
	private float[] lowPassLfe(int channel, float[] input, int frames) {
		return lowPassLfe(channel, input, frames, wetLfeState1, wetLfeState2,
			wetLfeScratch);
	}

	private float[] lowPassLateLfe(int source, float[] input, int frames) {
		return lowPassLfe(source, input, frames, lateLfeState1, lateLfeState2,
			lateLfeScratch);
	}

	private float[] lowPassLfe(int channel, float[] input, int frames,
							   double[] state1Values, double[] state2Values,
							   float[] scratch) {
		Biquad filter = wetLfeFilter;
		double state1 = state1Values[channel];
		double state2 = state2Values[channel];
		for (int index = 0; index < frames; index++) {
			double sample = input[index];
			double output = filter.b0() * sample + state1;
			state1 = filter.b1() * sample - filter.a1() * output + state2;
			state2 = filter.b2() * sample - filter.a2() * output;
			scratch[index] = (float) output;
		}
		state1Values[channel] = state1;
		state2Values[channel] = state2;
		return scratch;
	}

	/** Phase B: fill one reflection input and queue it with the backend. */
	private void fillReflectionInput(ReflectionSlot slot, int frames) {
		if (slot.key.isEmpty()) {
			return;
		}
		double startDelay = slot.delayFrames;
		double endDelay = startDelay
			+ (slot.targetDelayFrames - startDelay) * delaySmoothing(frames);
		slot.delayFrames = endDelay;
		long startFrame = rawHistoryWriteFrame - frames;
		float[] input = reflectionInputScratch;
		for (int i = 0; i < frames; i++) {
			// Glide the delay within the block so the read pointer stays
			// continuous at block boundaries (no per-block delay jump).
			double delay = startDelay
				+ (endDelay - startDelay) * ((i + 1.0) / frames);
			input[i] = rawSample(slot.channel, startFrame + i - delay);
		}
		firBackend.process(slot.streamId, input, 0, frames, slot.outputScratch);
	}

	/** Phase D: consume one reflection output after the backend batch. */
	private void consumeReflectionOutput(ReflectionSlot slot, int frames) {
		int buffer = slot.freeBuffers.removeFirst();
		if (slot.key.isEmpty()) {
			slot.pushPeak(0.0f);
			uploadSilence(buffer, frames);
			alSourceQueueBuffers(slot.source, buffer);
			ensureSourcePlaying(slot.source);
			return;
		}
		applyReflectionEnvelope(slot, slot.outputScratch, frames);
		slot.pushPeak(OutputLimiter.blockPeak(slot.outputScratch, frames,
			!float32Buffers));
		uploadSamples(buffer, slot.outputScratch, frames);
		alSourceQueueBuffers(slot.source, buffer);
		ensureSourcePlaying(slot.source);
		if (slot.fadingOut && slot.envelope <= 0.0f) {
			retireReflectionSlot(slot);
		}
	}

	private static double delaySmoothing(int frames) {
		return 1.0 - Math.exp(-frames
			/ (REFLECTION_DELAY_SMOOTHING_SECONDS * SAMPLE_RATE));
	}

	/** 30 ms sample-domain fade for tap appearance/disappearance. */
	private static void applyReflectionEnvelope(ReflectionSlot slot,
												float[] samples, int frames) {
		float envelope = slot.envelope;
		float step = slot.envelopeStep;
		for (int i = 0; i < frames; i++) {
			if (envelope > 1.0f) {
				envelope = 1.0f;
				if (step > 0.0f) {
					step = 0.0f;
				}
			} else if (envelope < 0.0f) {
				envelope = 0.0f;
				if (step < 0.0f) {
					step = 0.0f;
				}
			}
			samples[i] *= envelope;
			envelope += step;
		}
		slot.envelope = Math.max(0.0f, Math.min(1.0f, envelope));
		slot.envelopeStep = step;
	}

	private void retireReflectionSlot(ReflectionSlot slot) {
		slot.key = "";
		slot.assigned = false;
		slot.fadingOut = false;
		slot.envelope = 0.0f;
		slot.envelopeStep = 0.0f;
		slot.gain = 0.0f;
		slot.targetGain = 0.0f;
		slot.appliedGain = 0.0f;
		slot.nextTarget = 0.0f;
		slot.clearPeaks();
		firBackend.reset(slot.streamId);
		alSourcef(slot.source, AL_GAIN, 0.0f);
	}

	private void ensureSourcePlaying(int source) {
		if (source == 0 || !started || paused) {
			return;
		}
		if (alGetSourcei(source, AL_SOURCE_STATE) != AL_PLAYING) {
			alSourcePlay(source);
		}
	}

	private void startAll() {
		long now = SOFTDeviceClock.alcGetInteger64vSOFT(currentDevice(), SOFTDeviceClock.ALC_DEVICE_CLOCK_SOFT);
		long scheduled = now + 150_000_000L;
		scheduledStartSystemNanos = System.nanoTime() + 150_000_000L;
		for (int source = 0; source < directSourceCount; source++) {
			if (sources[source] != 0) {
				SOFTSourceStartDelay.alSourcePlayAtTimeSOFT(sources[source], scheduled);
			}
		}
		for (ReflectionSlot slot : reflectionSlots) {
			if (slot != null) {
				SOFTSourceStartDelay.alSourcePlayAtTimeSOFT(slot.source, scheduled);
			}
		}
		for (int source : wetSources) {
			if (source != 0) {
				SOFTSourceStartDelay.alSourcePlayAtTimeSOFT(source, scheduled);
			}
		}
		started = true;
		if (directSourceCount == 0 || sources[0] == 0) {
			// A layout with no physical speakers is valid (video-only or a
			// receiver whose speakers are all unwired). Never query or play
			// source handle 0: OpenAL reports AL_INVALID_NAME and the old code
			// then killed the audio thread. The clock falls back to the
			// scheduled-start path in updateClock().
			CinemaLog.info(CinemaLog.AUDIO,
				"start scheduled without direct sources (reflection={}, wet={}, muted={})",
				reflectionSourceBudget, wetSourcesAllocated ? WET_SOURCES : 0,
				masterMuted);
		} else {
			CinemaLog.info(CinemaLog.AUDIO, "six sources scheduled in {} ms (src0 state={}, gain={}, queued={}, muted={})",
				String.format("%.1f", (scheduled - now) / 1e6),
				alGetSourcei(sources[0], AL_SOURCE_STATE),
				String.format("%.3f", alGetSourcef(sources[0], AL_GAIN)),
				alGetSourcei(sources[0], AL_BUFFERS_QUEUED),
				masterMuted);
		}
		checkError("startAll");
	}

	private long currentDevice() {
		if (threadLocalContext) {
			// ALC_EXT_thread_local_context is not visible to
			// alcGetCurrentContext(); that call only reports the process-wide
			// context, which here is Minecraft's (or none). The engine's own
			// device handle is authoritative on the audio thread.
			return deviceHandle;
		}
		long context = ALC10.alcGetCurrentContext();
		if (context == NULL) {
			return NULL;
		}
		return ALC10.alcGetContextsDevice(context);
	}

	private void applyPauseState() {
		if (paused == appliedPaused) {
			return;
		}
		appliedPaused = paused;
		for (int source = 0; source < directSourceCount; source++) {
			if (sources[source] == 0) {
				continue;
			}
			if (paused) {
				alSourcePause(sources[source]);
			} else {
				alSourcePlay(sources[source]);
			}
		}
		for (ReflectionSlot slot : reflectionSlots) {
			if (slot == null) {
				continue;
			}
			if (paused) {
				alSourcePause(slot.source);
			} else {
				alSourcePlay(slot.source);
			}
		}
		for (int source : wetSources) {
			if (source == 0) {
				continue;
			}
			if (paused) {
				alSourcePause(source);
			} else {
				alSourcePlay(source);
			}
		}
	}

	private void updateClock() {
		if (masterQueue.isEmpty()) {
			audiblePts = lastEndPts;
			return;
		}
		if (directSourceCount == 0 || sources[0] == 0) {
			// No physical channels (or source 0 could not be allocated): advance
			// the media clock from the scheduled start instead of querying a
			// non-existent OpenAL source.
			if (!started || paused || scheduledStartSystemNanos == 0L) {
				return;
			}
			double elapsed = (System.nanoTime() - scheduledStartSystemNanos) / 1.0e9;
			audiblePts = Math.max(0.0, resetStartPts + Math.max(0.0, elapsed));
			while (!masterQueue.isEmpty()) {
				ChunkMeta meta = masterQueue.peekFirst();
				if (meta.startPtsSeconds + meta.durationSeconds
					> audiblePts + 0.001) {
					break;
				}
				masterQueue.removeFirst();
			}
			latencySeconds = 0.0;
			return;
		}
		int state = alGetSourcei(sources[0], AL_SOURCE_STATE);
		if (state != AL_PLAYING && state != AL_PAUSED) {
			audiblePts = lastEndPts;
			return;
		}
		latencyQuery.clear();
		SOFTSourceLatency.alGetSourcedvSOFT(sources[0],
			SOFTSourceLatency.AL_SEC_OFFSET_LATENCY_SOFT, latencyQuery);
		double offset = latencyQuery.get(0);
		double latency = latencyQuery.get(1);
		latencySeconds = Double.isFinite(latency)
			? Math.max(0.0, latency) : 0.0;
		ChunkMeta meta = masterQueue.peekFirst();
		audiblePts = clockPtsForSource(meta.startPtsSeconds(), offset,
			latencySeconds, state == AL_PLAYING, meta.directDelaySeconds());
	}

	/**
	 * Media timestamp represented by one OpenAL source offset. A source whose
	 * direct path is delayed relative to the nearest speaker is reading older
	 * media at the same queue offset, so its direct flight delay is removed.
	 */
	static double clockPtsForSource(double queueStartPtsSeconds,
									double sourceOffsetSeconds,
									double latencySeconds,
									boolean playing,
									double directDelaySeconds) {
		if (!Double.isFinite(queueStartPtsSeconds)
			|| !Double.isFinite(sourceOffsetSeconds)) {
			return 0.0;
		}
		double delay = Double.isFinite(directDelaySeconds)
			? Math.max(0.0, directDelaySeconds) : 0.0;
		double latency = Double.isFinite(latencySeconds)
			? Math.max(0.0, latencySeconds) : 0.0;
		double pts = queueStartPtsSeconds + sourceOffsetSeconds - delay;
		if (playing) {
			pts -= latency;
		}
		return Math.max(0.0, pts);
	}

	private void reclaimProcessed() {
		for (int source = 0; source < directSourceCount; source++) {
			if (sources[source] == 0) {
				continue;
			}
			int processed = alGetSourcei(sources[source], AL_BUFFERS_PROCESSED);
			if (processed <= 0) {
				continue;
			}
			directReclaimScratch.clear();
			int count = Math.min(processed, directReclaimScratch.capacity());
			directReclaimScratch.limit(count);
			alSourceUnqueueBuffers(sources[source], directReclaimScratch);
			for (int i = 0; i < count; i++) {
				freeBuffers[source].addLast(directReclaimScratch.get(i));
			}
			directReclaimScratch.limit(directReclaimScratch.capacity());
			if (source == 0) {
				for (int i = 0; i < count && !masterQueue.isEmpty(); i++) {
					masterQueue.removeFirst();
				}
			}
		}
		for (ReflectionSlot slot : reflectionSlots) {
			if (slot == null) {
				continue;
			}
			int processed = alGetSourcei(slot.source, AL_BUFFERS_PROCESSED);
			if (processed <= 0) {
				continue;
			}
			reflectionReclaimScratch.clear();
			int count = Math.min(processed, reflectionReclaimScratch.capacity());
			reflectionReclaimScratch.limit(count);
			alSourceUnqueueBuffers(slot.source, reflectionReclaimScratch);
			for (int i = 0; i < count; i++) {
				slot.freeBuffers.addLast(reflectionReclaimScratch.get(i));
			}
			reflectionReclaimScratch.limit(reflectionReclaimScratch.capacity());
		}
		if (wetSourcesAllocated) {
			for (int channel = 0; channel < WET_SOURCES; channel++) {
				int processed = alGetSourcei(wetSources[channel],
					AL_BUFFERS_PROCESSED);
				if (processed <= 0) {
					continue;
				}
				reflectionReclaimScratch.clear();
				int count = Math.min(processed, reflectionReclaimScratch.capacity());
				reflectionReclaimScratch.limit(count);
				alSourceUnqueueBuffers(wetSources[channel], reflectionReclaimScratch);
				for (int i = 0; i < count; i++) {
					wetFreeBuffers[channel].addLast(reflectionReclaimScratch.get(i));
				}
				reflectionReclaimScratch.limit(reflectionReclaimScratch.capacity());
			}
		}
	}

	private void cleanup() {
		// Reset only. reset()/flush() calls cleanup() and then rebuilds the
		// OpenAL source pool on the same engine, so closing the backend here
		// would permanently disable the CUDA FIR path for the rest of the
		// session (every later beginBlock() would throw "backend is closed").
		// run()'s finally owns the single close().
		firBackend.resetAll();
		if (rirDirectPath != null) {
			rirDirectPath.reset();
		}
		if (lateRirPath != null) {
			lateRirPath.reset();
		}
		if (lowFrequencyPath != null) {
			lowFrequencyPath.reset();
		}
		if (!ensureCinemaContext()) {
			forgetOpenAlHandles();
			return;
		}
		for (int i = 0; i < MAX_DIRECT_SOURCES; i++) {
			releaseDirectSource(i);
		}
		directSourceCount = 0;
		for (int index = 0; index < reflectionSlots.length; index++) {
			releaseReflectionSlot(index);
		}
		reflectionSourceBudget = 0;
		for (int channel = 0; channel < WET_SOURCES; channel++) {
			if (wetSources[channel] != 0) {
				alSourceStop(wetSources[channel]);
				alDeleteSources(wetSources[channel]);
				wetSources[channel] = 0;
			}
			for (int buffer : wetBuffers[channel]) {
				if (buffer != 0) {
					alDeleteBuffers(buffer);
				}
			}
			Arrays.fill(wetBuffers[channel], 0);
			wetFreeBuffers[channel].clear();
		}
		wetSourcesAllocated = false;
		appliedLateReflectionVersion = -1;
		appliedWetLayoutVersion = -1;
		lateBus.clear();
	}

	/**
	 * Drops every per-context OpenAL handle without issuing calls against a
	 * context/device that is gone. Used before switching devices so stale
	 * handles can never be deleted in the next context.
	 */
	private void forgetOpenAlHandles() {
		Arrays.fill(sources, 0);
		for (int i = 0; i < MAX_DIRECT_SOURCES; i++) {
			Arrays.fill(buffers[i], 0);
			freeBuffers[i].clear();
			monoShortBuffers[i] = null;
			monoFloatBuffers[i] = null;
			appliedGains[i] = Float.NaN;
			Arrays.fill(directPeakHistory[i], 0.0f);
			directDelayFrames[i] = 0.0;
			directTargetDelayFrames[i] = 0.0;
		}
		directSourceCount = 0;
		directPeakIndex = 0;
		Arrays.fill(reflectionSlots, null);
		reflectionSourceBudget = 0;
		appliedReflectionVersion = -1;
		Arrays.fill(wetSources, 0);
		for (int channel = 0; channel < WET_SOURCES; channel++) {
			Arrays.fill(wetBuffers[channel], 0);
			wetFreeBuffers[channel].clear();
			Arrays.fill(wetPeakHistory[channel], 0.0f);
		}
		wetPeakIndex = 0;
		wetSourcesAllocated = false;
		appliedWetPointCount = -1;
		appliedLateReflectionVersion = -1;
		appliedWetLayoutVersion = -1;
		lateBus.clear();
	}

	private void recordLateDsp(long startNanos) {
		long elapsed = System.nanoTime() - startNanos;
		double previous = lateDspNanos;
		lateDspNanos = previous <= 0.0 ? elapsed
			: previous * 0.95 + elapsed * 0.05;
	}

	private static void checkError(String where) {
		int error = alGetError();
		if (error != AL_NO_ERROR) {
			throw new IllegalStateException("OpenAL error 0x" + Integer.toHexString(error) + " at " + where);
		}
	}

	private synchronized void closeDevice() {
		long context = contextHandle;
		long device = deviceHandle;
		contextHandle = NULL;
		deviceHandle = NULL;
		if (context != NULL) {
			if (ALC10.alcGetCurrentContext() == context) {
				ALC10.alcMakeContextCurrent(previousGlobalContext != NULL
					? previousGlobalContext : NULL);
			}
			ALC10.alcDestroyContext(context);
		}
		if (device != NULL && ownsDevice) {
			ALC10.alcCloseDevice(device);
		}
	}

	private void performFlush() {
		boolean valid = true;
		for (int i = 0; i < directSourceCount; i++) {
			if (sources[i] == 0) {
				continue;
			}
			alSourceStop(sources[i]);
			int queued = alGetSourcei(sources[i], AL_BUFFERS_QUEUED);
			if (queued > 0) {
				IntBuffer released = BufferUtils.createIntBuffer(queued);
				alSourceUnqueueBuffers(sources[i], released);
				for (int j = 0; j < queued; j++) {
					int buffer = released.get(j);
					if (buffer == 0) {
						valid = false;
					} else {
						freeBuffers[i].addLast(buffer);
					}
				}
			}
			alSourcei(sources[i], AL_BUFFER, 0);
			// alSourceStop keeps the old playback offset. Without rewinding,
			// newly queued buffers can start past their end, which is heard as
			// silence after a seek/restart even though the clock keeps moving.
			alSourceRewind(sources[i]);
			appliedGains[i] = Float.NaN;
		}
		appliedLayoutVersion = -1;
		firBackend.resetAll();
		if (rirDirectPath != null) {
			rirDirectPath.reset();
		}
		resetDspState();
		Arrays.fill(directDelayFrames, 0.0);
		Arrays.fill(directTargetDelayFrames, 0.0);
		for (ReflectionSlot slot : reflectionSlots) {
			if (slot == null) {
				continue;
			}
			alSourceStop(slot.source);
			int queued = alGetSourcei(slot.source, AL_BUFFERS_QUEUED);
			if (queued > 0) {
				IntBuffer released = BufferUtils.createIntBuffer(queued);
				alSourceUnqueueBuffers(slot.source, released);
				for (int j = 0; j < queued; j++) {
					int buffer = released.get(j);
					if (buffer == 0) {
						valid = false;
					} else {
						slot.freeBuffers.addLast(buffer);
					}
				}
			}
			alSourcei(slot.source, AL_BUFFER, 0);
			alSourceRewind(slot.source);
			firBackend.reset(slot.streamId);
			slot.key = "";
			slot.assigned = false;
			slot.fadingOut = false;
			slot.envelope = 0.0f;
			slot.envelopeStep = 0.0f;
			slot.gain = 0.0f;
			slot.targetGain = 0.0f;
			slot.appliedGain = 0.0f;
			alSourcef(slot.source, AL_GAIN, 0.0f);
		}
		if (wetSourcesAllocated) {
			for (int channel = 0; channel < WET_SOURCES; channel++) {
				alSourceStop(wetSources[channel]);
				int queued = alGetSourcei(wetSources[channel], AL_BUFFERS_QUEUED);
				if (queued > 0) {
					IntBuffer released = BufferUtils.createIntBuffer(queued);
					alSourceUnqueueBuffers(wetSources[channel], released);
					for (int i = 0; i < queued; i++) {
						int buffer = released.get(i);
						if (buffer == 0) {
							valid = false;
						} else {
							wetFreeBuffers[channel].addLast(buffer);
						}
					}
				}
				alSourcei(wetSources[channel], AL_BUFFER, 0);
				alSourceRewind(wetSources[channel]);
				alSourcef(wetSources[channel], AL_GAIN, 0.0f);
			}
		}
		resetLateReflection();
		clearRawHistory();
		appliedReflectionVersion = -1;
		int error = alGetError();
		if (error != AL_NO_ERROR) {
			CinemaLog.warn(CinemaLog.AUDIO, "flush failed with OpenAL error 0x{}; rebuilding sources",
				Integer.toHexString(error));
			valid = false;
		}
		if (!valid || !allBuffersFree()) {
			// Last-resort recovery for an inconsistent source pool. This is the
			// only path in flush that recreates sources.
			cleanup();
			for (Deque<Integer> free : freeBuffers) {
				free.clear();
			}
			setupSources();
		}
		clearQueues();
		started = false;
		startRequested = false;
		paused = false;
		appliedPaused = false;
		audiblePts = resetStartPts;
		latencySeconds = 0;
		scheduledStartSystemNanos = 0;
		lastEndPts = resetStartPts;
	}

	private void resetDspState() {
		if (lateRirPath != null) {
			lateRirPath.resetState();
		}
		if (lowFrequencyPath != null) {
			lowFrequencyPath.resetState();
		}
		if (directCrossover != null) {
			directCrossover.reset();
		}
		if (lateCrossover != null) {
			lateCrossover.reset();
		}
		if (lowPathCrossover != null) {
			lowPathCrossover.reset();
		}
		Arrays.fill(lateLfeState1, 0.0);
		Arrays.fill(lateLfeState2, 0.0);
	}

	private boolean allBuffersFree() {
		for (int i = 0; i < directSourceCount; i++) {
			if (sources[i] != 0
				&& freeBuffers[i].size() != BUFFER_COUNT) {
				return false;
			}
		}
		for (ReflectionSlot slot : reflectionSlots) {
			if (slot != null && slot.freeBuffers.size() != BUFFER_COUNT) {
				return false;
			}
		}
		for (Deque<Integer> free : wetFreeBuffers) {
			if (wetSourcesAllocated && free.size() != BUFFER_COUNT) {
				return false;
			}
		}
		return true;
	}

	private void performReset() {
		cleanup();
		for (Deque<Integer> free : freeBuffers) {
			free.clear();
		}
		clearQueues();
		started = false;
		startRequested = false;
		paused = false;
		appliedPaused = false;
		audiblePts = resetStartPts;
		latencySeconds = 0;
		scheduledStartSystemNanos = 0;
		lastEndPts = resetStartPts;
		setupSources();
	}

	private void clearQueues() {
		input.clear();
		masterQueue.clear();
		pendingChunk = null;
		pendingFrameOffset = 0;
		clearPeakHistory();
	}

	@Override
	public void close() {
		if (!closeStarted.compareAndSet(false, true)) {
			return;
		}
		running.set(false);
		thread.interrupt();
		OPEN_ENGINES.remove(this);
		// Do not join/close the OpenAL device on the caller (render) thread:
		// source deletion, CUDA buffer release and alcDestroyContext can take
		// tens of milliseconds and would appear as a stop-time frame spike.
		Thread cleanup = new Thread(() -> {
			try {
				thread.join(5_000L);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}
			if (thread.isAlive()) {
				CinemaLog.warn(CinemaLog.AUDIO,
					"audio thread did not stop; leaving device open");
				return;
			}
			closeDevice();
		}, "cinema-audio-cleanup");
		cleanup.setDaemon(true);
		cleanup.start();
	}

	private record ChunkMeta(double startPtsSeconds, double durationSeconds,
							 double directDelaySeconds) {
	}

	/**
	 * Serializes reset/flush requests from caller threads to the audio thread.
	 * Every request keeps its own start timestamp and completion latch, so a
	 * newer seek cannot overwrite an older waiter's signal or origin.
	 */
	static final class ResetQueue {
		private final Deque<Request> pending = new ArrayDeque<>();
		private long generation;

		record Request(long generation, double startPts, boolean fullReset,
					   CountDownLatch done) {
		}

		static double normalizeStartPts(double startPts) {
			return Double.isFinite(startPts) ? Math.max(0.0, startPts) : 0.0;
		}

		synchronized Request enqueue(double startPts, boolean fullReset) {
			Request request = new Request(++generation,
				normalizeStartPts(startPts), fullReset, new CountDownLatch(1));
			pending.addLast(request);
			return request;
		}

		synchronized Request poll() {
			return pending.pollFirst();
		}

		synchronized void failAll() {
			Request request;
			while ((request = pending.pollFirst()) != null) {
				request.done().countDown();
			}
		}
	}

	private boolean applyPendingReset() {
		ResetQueue.Request request = resetQueue.poll();
		if (request == null) {
			return false;
		}
		resetStartPts = request.startPts();
		try {
			if (request.fullReset()) {
				performReset();
			} else {
				performFlush();
			}
		} finally {
			request.done().countDown();
		}
		return true;
	}

	/**
	 * Immutable direct-source layout. All seven arrays are published together
	 * through one volatile reference so the audio thread cannot observe a
	 * layout where, for example, the channel mapping is new but the gains are
	 * still from the previous update.
	 */
	private record DirectLayout(int[] channels, float[][] positions, float[] gains,
								MinimumPhaseFir[] filters, float[] occlusionGains,
								float[] lateSendGains, float[] delays) {
		private static final DirectLayout EMPTY = new DirectLayout(
			new int[0], new float[0][], new float[0], new MinimumPhaseFir[0],
			new float[0], new float[0], new float[0]);
	}

	/** Immutable wet-output layout: point count, positions and LFE indices. */
	private record WetState(int count, float[][] positions, int[] lfe) {
		private static final WetState EMPTY =
			new WetState(0, new float[0][], new int[0]);
	}

	/**
	 * Immutable geometric late-tap snapshot. Taps and their acceptance limits
	 * are published together so a tap list is never paired with another
	 * update's delay cap or gain floor.
	 */
	private record TapState(List<LateReflectionBus.Tap> taps,
							double maxDelaySeconds, float minGain,
							LateTailProfile tailProfile) {
		private static final TapState EMPTY =
			new TapState(List.of(), lateBusMaxDelaySeconds(), 0.0f, null);
	}

	/** One fixed reflection source plus its delay/fade/filter state. */
	private static final class ReflectionSlot {
		private final int streamId;
		private final float[] outputScratch = new float[BLOCK_FRAMES];
		private int source;
		private final int[] buffers = new int[BUFFER_COUNT];
		private final Deque<Integer> freeBuffers = new ArrayDeque<>(BUFFER_COUNT);
		private final float[] position = new float[3];
		private final float[] targetPosition = new float[3];
		private String key = "";
		private int channel;
		private float gain;
		private float targetGain;
		private float appliedGain;
		private float envelope;
		private float envelopeStep;
		private boolean assigned;
		private boolean fadingOut;
		private double delayFrames;
		private double targetDelayFrames;
		private MinimumPhaseFir filter = MinimumPhaseFir.FLAT;
		private float nextTarget;
		private final float[] peakHistory = new float[BUFFER_COUNT];
		private int peakIndex;

		private ReflectionSlot(int streamId) {
			this.streamId = streamId;
		}

		private void pushPeak(float peak) {
			peakHistory[peakIndex] = peak;
			peakIndex = (peakIndex + 1) % BUFFER_COUNT;
		}

		private float peak() {
			float peak = 0.0f;
			for (float value : peakHistory) {
				if (value > peak) {
					peak = value;
				}
			}
			return peak;
		}

		private void clearPeaks() {
			Arrays.fill(peakHistory, 0.0f);
			peakIndex = 0;
		}
	}
}
