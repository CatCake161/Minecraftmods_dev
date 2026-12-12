package com.example.cinema.client.media;

import com.example.cinema.block.entity.AvReceiverBlockEntity;
import com.example.cinema.block.entity.SpeakerBlockEntity;
import com.example.cinema.CinemaLog;
import com.example.cinema.client.config.CinemaClientConfig;
import com.example.cinema.client.media.audio.AcousticScale;
import com.example.cinema.client.media.audio.acousticfir.CommonAcousticFirDesigner;
import com.example.cinema.client.media.audio.acousticfir.CommonAcousticFirProfile;
import com.example.cinema.client.media.audio.acousticfir.CommonAcousticFirService;
import com.example.cinema.client.media.audio.acousticfir.MaterialReflectionFilter;
import com.example.cinema.client.media.audio.acoustics.geometry.AcousticVoxelGrid;
import com.example.cinema.client.media.audio.acoustics.geometry.EdgeDiffractionSolver;
import com.example.cinema.client.media.audio.acoustics.geometry.ImageSourcePathSolver;
import com.example.cinema.client.media.audio.acoustics.geometry.ImageSourceSolver;
import com.example.cinema.client.media.audio.acoustics.geometry.MirrorPlane;
import com.example.cinema.client.media.audio.acoustics.geometry.MirrorPlaneDiscovery;
import com.example.cinema.client.media.audio.acoustics.geometry.Point3;
import com.example.cinema.client.media.audio.acoustics.geometry.ReflectionProbe;
import com.example.cinema.client.media.audio.acoustics.path.DiffuseRaySampler;
import com.example.cinema.client.media.audio.acoustics.path.DirectPropagationDelay;
import com.example.cinema.client.media.audio.acoustics.path.ReflectionDelayBudget;
import com.example.cinema.client.media.audio.acoustics.path.ReflectionDelayLimit;
import com.example.cinema.client.media.audio.acoustics.path.ReflectionPathTap;
import com.example.cinema.client.media.audio.acoustics.path.ReflectionTap;
import com.example.cinema.client.media.audio.acoustics.propagation.AirAbsorption;
import com.example.cinema.client.media.audio.acoustics.propagation.OcclusionResult;
import com.example.cinema.client.media.audio.acoustics.propagation.OcclusionScanner;
import com.example.cinema.client.media.audio.acoustics.room.AcousticMaterial;
import com.example.cinema.client.media.audio.acoustics.room.AcousticRoom;
import com.example.cinema.client.media.audio.acoustics.room.AcousticSurface;
import com.example.cinema.client.media.audio.debug.SourceDebugPoint;
import com.example.cinema.client.media.audio.acoustics.scene.AcousticScene;
import com.example.cinema.client.media.audio.acoustics.scene.RoomAcousticSnapshot;
import com.example.cinema.client.media.audio.dsp.CudaRayTracer;
import com.example.cinema.client.media.audio.dsp.CudaSpecularSolver;
import com.example.cinema.client.media.audio.dsp.HighFrequencyBands;
import com.example.cinema.client.media.audio.dsp.MinimumPhaseFir;
import com.example.cinema.client.media.audio.dsp.RtLateFieldBins;
import com.example.cinema.client.media.audio.ir.IrAcousticSnapshot;
import com.example.cinema.client.media.audio.playback.CinemaAudioEngine;
import com.example.cinema.client.media.audio.playback.ReflectionSource;
import com.example.cinema.client.media.audio.reflection.LateReflectionAudibility;
import com.example.cinema.client.media.audio.reflection.LateReflectionBus;
import com.example.cinema.client.media.audio.reflection.LateReflectionSettings;
import com.example.cinema.client.media.audio.reflection.LateReflectionTarget;
import com.example.cinema.client.media.audio.reflection.ScatterAccumulator;
import com.example.cinema.client.media.audio.reflection.ScatterRayBudget;
import com.example.cinema.client.media.audio.reflection.Vbap;
import com.example.cinema.client.media.audio.reflection.WetLayout;
import com.example.cinema.client.media.audio.rir.CudaSpecularPath;
import com.example.cinema.client.media.audio.rir.LateRirSnapshotDump;
import com.example.cinema.client.media.audio.rir.RtSolverDump;
import com.example.cinema.client.media.audio.rir.LateTailProfile;
import com.example.cinema.client.media.audio.rir.LegacyTapBaker;
import com.example.cinema.client.media.audio.rir.LowRirDebugStore;
import com.example.cinema.client.media.audio.rir.LowRirSet;
import com.example.cinema.client.media.audio.rir.SpatialRir;
import com.example.cinema.client.media.audio.speaker.SpeakerDataAssignments;
import com.example.cinema.client.media.audio.speaker.SpeakerDataProfile;
import com.example.cinema.client.media.audio.speaker.SpeakerDataRegistry;
import com.example.cinema.client.media.audio.speaker.SpeakerDirectivityService;
import com.example.cinema.client.media.audio.speaker.SubwooferBand;
import com.example.cinema.client.media.video.CinemaVideoTexture;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Client-side playback proxy for one AV receiver.
 *
 * <p>The receiver block entity is authoritative for intent, position, volume
 * and mute. This proxy only reacts to the synced state, opens a local decoder
 * for the receiver's media key, and keeps the local player near the expected
 * position.
 */
public final class AvReceiverPlayback {
	/** Time after a seek during which another seek is merged or rejected. */
	public static final long SEEK_COOLDOWN_MILLIS = 3_000L;
	private static final double MAX_DRIFT_SECONDS = 0.75;
	private static final long FAILURE_RETRY_MILLIS = 5_000L;
	private static final long MISSING_LOG_INTERVAL_MILLIS = 5_000L;
	/**
	 * Keep the active tap count below the engine pool so appearing taps always
	 * have a spare source to fade in.
	 */
	private static final int MAX_FIRST_ORDER_REFLECTIONS = 64;
	private static final int FIRST_ORDER_REFLECTIONS_PER_SPEAKER = 5;
	private static final int MAX_PREMIUM_ORDER2_REFLECTIONS = 16;
	private static final double MAX_PREMIUM_DELAY_SECONDS = 0.150;
	private static final int MAX_FAST_REFLECTION_PATHS = 320;
	/**
	 * The exact mirror phase solves order 2 only: every order >= 3 belongs to
	 * the CUDA ray tracer. The RT tail is diffuse-only, so the order-3
	 * specular low-frequency content is deliberately no longer provided by the
	 * exact solver; in exchange the rebuild no longer runs the exact order-3/4
	 * enumeration (~1 s of extra latency) nor duplicates the RT tail.
	 */
	private static final int LATE_PATH_FAST_ORDER = 2;
	private static final double LATE_PATH_STABLE_MS_PER_SPEED = 1_200.0;
	private static final int FIRST_ORDER_RAYS_PER_PATH = 2;
	private static final int MAX_FIRST_ORDER_RAY_PATHS_PER_CHANNEL = 3;
	private static final int MAX_ORDER_RAY_PATHS_PER_CHANNEL_ORDER = 2;
	private static final int HIGHER_ORDER_RAYS_PER_PATH = 1;
	/** Per-tick ceiling for the late-path publish stage. */
	private static final long PUBLISH_SLICE_NANOS = 1_500_000L;
	/** Minimum interval between diffuse-bed republishes. */
	private static final long SCATTER_REFRESH_MILLIS = 750L;
	/**
	 * Lowest order the kernel emits NEE for. All RT taps then go through the
	 * same delay/direction aggregation and the same RIR.
	 */
	private static final int RT_MIN_ORDER = 1;
	private static final int RT_LATE_MIN_ORDER = 3;
	private static final double RT_EARLY_MAX_DELAY_SECONDS = 0.080;
	private static final int RT_EARLY_MAX_TAPS = 1_024;
	private static final int DIFFRACTION_MAX_TAPS = 64;
	/** RT diffuse is enabled through the same path as the late field. */
	private static final boolean RT_EARLY_DIFFUSE_ENABLED =
		Boolean.parseBoolean(System.getProperty(
			"cinema.audio.rtEarlyDiffuse", "true"));
	/** No late-bus taps published yet (empty or freshly reset build). */
	private static final int PUBLISHED_ORDER_NONE = 0;
	/** Exact order-2 mirror taps are on the bus; order >= 3 waits for RT. */
	private static final int PUBLISHED_ORDER_MIRROR = 2;
	/** The CUDA ray-traced order >= 3 tail is on the bus. */
	private static final int PUBLISHED_ORDER_RT = 3;
	private static final float RT_MAX_DISTANCE_METERS = 80.0f;
	private static final int RT_GRID_MARGIN = 8;
	private static final double RT_DAMPING_HZ = 6_000.0;
	/** Strongest RT taps kept for the unified RIR; density over bus slots. */
	private static final int RT_TAP_CANDIDATES = 8_192;
	/**
	 * Phase step between accumulated RT passes. A golden-ratio step keeps the
	 * per-pass ray sets maximally decorrelated, which is what makes the
	 * multi-pass average converge.
	 */
	private static final double RT_PASS_PHASE_STEP = 0.6180339887498949;
	/** Listener drift (squared blocks) that invalidates an RT accumulation. */
	private static final double RT_ACCUM_MOVE_TOLERANCE_SQR = 0.05 * 0.05;
	private static final double MAX_CHANNEL_GAIN =
		Math.pow(10.0, 12.0 / 20.0);
	private static final double MAX_LATE_SEND_GAIN = 8.0;

	private final BlockPos receiverPos;
	private final ResourceLocation textureId;
	private final CinemaVideoTexture texture;
	private CinemaAudioEngine audio;
	private boolean textureRegistered;
	private CinemaPlayer player;
	private String mediaKey = "";
	private long mediaSize = -1L;
	private String mediaSha256 = "";
	private String failedKey = "";
	private long failedAtMillis;
	private long openedAtMillis;
	private long lastMissingLogMillis;
	private double clockOffset;
	private boolean clockAligned;
	private double lastExpectedSeconds = Double.NaN;
	private long seekGraceUntilMillis;
	private long seekCooldownUntilMillis;
	private double pendingSeekSeconds = Double.NaN;
	private boolean missing;
	private int physicalChannels;
	private int physicalSpeakers;
	private float[][] physicalSpeakerPositions =
		new float[CinemaAudioEngine.CHANNELS][];
	private float[][] physicalSpeakerWorldPositions = new float[0][];
	private int[] physicalSpeakerChannels = new int[0];
	private final Map<BlockPos, MinimumPhaseFir> sourceFilterCache = new HashMap<>();
	private long lastReflectionUpdateMillis;
	private long lastLateReflectionUpdateMillis;
	private long lastLateReflectionLogMillis;
	private long lastReflectionRoomVersion = Long.MIN_VALUE;
	private Vec3 lastReflectionListener;
	private final Map<String, MinimumPhaseFir> reflectionFilters = new HashMap<>();
	private int lastReflectionLogCount = -1;
	private long lastReflectionLogMillis;
	private long lastWetLayoutLogMillis;
	private long lastScatterRefreshMillis;
	private Vec3 debugListener;
	private Vec3 debugForward;
	private Vec3 tapListener;
	private Vec3 tapForward;
	private ClientLevel debugLevel;
	private volatile List<SourceDebugPoint> debugSources = List.of();
	private int lastWetPointCount;
	private int lastWetPhysicalCount;
	private int lastWetActiveCount;
	private boolean lastSourceDebugEnabled;
	private final LatePathRequest[] latePathRequests =
		new LatePathRequest[CinemaAudioEngine.MAX_DIRECT_SOURCES];
	private final List<LatePathCandidate> latePathCandidates = new ArrayList<>();
	private int latePathNextSource;
	private ImageSourcePathSolver.Session latePathSession;
	private LatePathRequest latePathRequest;
	private List<LateReflectionBus.Tap> latePathTaps = List.of();
	private List<LateReflectionBus.Tap> currentLateTaps = List.of();
	/** Per-input, per-band EDR tail profile from the last RT pass, or null. */
	private LateTailProfile rtTailProfile;
	private WetLayout.Layout lastWetLayout;
	/**
	 * Read-only copies of the layout/taps last published to the engine, kept
	 * for the offline impulse-response measurement. They are plain references:
	 * the arrays/lists are rebuilt, never mutated, by this class.
	 */
	private int[] engineSourceChannels = new int[0];
	private float[][] enginePositions = new float[0][];
	private float[] engineGains = new float[0];
	private MinimumPhaseFir[] engineFilters = new MinimumPhaseFir[0];
	private float[] engineOcclusionGains = new float[0];
	private float[] engineLateSendGains = new float[0];
	private float[] engineDelays = new float[0];
	private List<LateReflectionBus.Tap> engineLateTaps = List.of();
	private double engineLateMaxDelaySeconds =
		CinemaAudioEngine.lateBusMaxDelaySeconds();
	private float engineLateMinGain;
	private LateReflectionSettings engineLateSettings = LateReflectionSettings.OFF;
	private float lastVolume = 1.0f;
	private boolean lastMuted;
	private CudaRayTracer rtTracer;
	private AcousticVoxelGrid rtGrid;
	private long rtGridRoomVersion = Long.MIN_VALUE;
	private boolean rtGridFailed;
	private final CudaSpecularPath cudaSpecularPath = new CudaSpecularPath();
	/** In-flight order >= 3 accumulation; one GPU pass per tick. */
	private RtBuild rtBuild;
	/** Reusable bin grid for the next accumulation (~4 MB, allocated lazily). */
	private RtLateFieldBins rtBins;
	/** A build was discarded while moving; wait for stability before retrying. */
	private boolean rtRestartPending;
	/** Monotonic pass counter behind the golden-ratio ray-set phase. */
	private long rtPassSerial;
	private float[] physicalSpeakerDirectDelays = new float[0];
	private SpeakerDataProfile[] physicalSpeakerProfiles = new SpeakerDataProfile[0];
	private Vec3[] physicalSpeakerFronts = new Vec3[0];
	private Vec3[] physicalSpeakerForwards = new Vec3[0];
	private SubwooferBand[] physicalSpeakerSubwoofers = new SubwooferBand[0];
	private float[] physicalSpeakerGains = new float[0];
	private List<LateReflectionBus.Tap> scatterTaps = List.of();
	private List<LateReflectionBus.Tap> diffuseRayTaps = List.of();
	private List<LateReflectionBus.Tap> order2RayTaps = List.of();
	private final ScatterRayBudget scatterRayBudget = new ScatterRayBudget();
	private final WetLayout.Builder wetLayoutBuilder = new WetLayout.Builder();
	private List<ScatterContribution> firstOrderScatter = List.of();
	private List<ScatterContribution> order2Scatter = List.of();
	private int scatterTapsAboveDelay;
	private double scatterEnergy;
	private List<ReflectionSource> premiumOrder2Sources = List.of();
	private List<ReflectionSource> specularReflections = List.of();
	private List<LateReflectionBus.Tap> earlySpecularTaps = List.of();
	private List<LateReflectionBus.Tap> diffractionTaps = List.of();
	private List<LateReflectionBus.Tap> rtEarlyTaps = List.of();	private boolean rtEarlyReady;
	private List<LateReflectionBus.Tap> gpuSpecularLateTaps = List.of();
	private long lastEarlyMatrixRefreshMillis;
	private List<ReflectionSource> currentReflectionSources = List.of();
	private final Map<String, MinimumPhaseFir> premiumReflectionFilters = new HashMap<>();
	private Vec3 lastLatePathListener;
	private Vec3 lastLatePathSample;
	private long lastLatePathSampleMillis;
	private long lastLatePathMoveMillis;
	private long latePathRequestRoomVersion = Long.MIN_VALUE;
	private long lastLatePathResetMillis;
	private boolean latePathResetPending;
	private ReflectionDelayLimit latePathDelayLimit =
		ImageSourcePathSolver.DEFAULT_DELAY_LIMIT;
	private boolean latePathBuildActive;
	/**
	 * Published late-bus progress: {@link #PUBLISHED_ORDER_NONE} before the
	 * first publish, {@link #PUBLISHED_ORDER_MIRROR} once the exact order-2
	 * mirrors are on the bus, and {@link #PUBLISHED_ORDER_RT} once the
	 * ray-traced order >= 3 tail replaced them.
	 */
	private int publishedOrder = PUBLISHED_ORDER_NONE;
	private long latePathBuildStartMillis;
	private long latePathBuildNanos;
	private int latePathDelayRejected;
	private double latePathMoveEma;
	private boolean lastLateReflectionEnabled;
	private boolean lastScatteringEnabled;
	private boolean lastLateMaterialEq;
	private boolean lastRayTracingEnabled;
	private long lastSpeakerSettingsHash = Long.MIN_VALUE;
	/** Direct propagation delay per physical speaker key, in seconds. */
	private final Map<String, Double> directDelayBySource = new HashMap<>();
	private double directReferencePower;
	private double lateBusMaxDelaySeconds =
		CinemaAudioEngine.maxReflectionDelaySeconds();
	private double lateBusRt60Seconds;
	private int lateTapsAboveDelay;

	private record LatePathRequest(SpeakerBlockEntity speaker, int channel,
								   List<MirrorPlane> planes, Vec3 source) {
	}

	private record SpeakerRoute(SpeakerBlockEntity speaker, int channel,
								float[] position, float gain,
								MinimumPhaseFir filter, float occlusionGain,
								float lateSendGain, double distanceSqr,
								double distanceMeters) {
	}

	private record LatePathCandidate(ReflectionPathTap path,
									 SpeakerBlockEntity speaker) {
	}

	/** Energy-weighted input for one diffuse send tap. */
	private record ScatterContribution(int channel, double energy,
									   double delaySeconds, double dampingHz,
									   AcousticMaterial material) {
	}

	private record PathScatterResult(List<ScatterContribution> contributions,
									 List<LateReflectionBus.Tap> rays) {
	}

	private record DirectionalPlan(Map<String, ScatterRayBudget.Budget> budgets,
								   Set<String> pathKeys) {
	}

	private record RayResult(List<LateReflectionBus.Tap> taps,
							 Set<String> pathKeys) {
	}

	AvReceiverPlayback(BlockPos receiverPos) {
		this.receiverPos = receiverPos;
		this.textureId = AvReceiverPlaybackManager.nextTextureId();
		this.texture = new CinemaVideoTexture();
		Minecraft.getInstance().getTextureManager().register(textureId, texture);
		this.textureRegistered = true;
	}

	public BlockPos receiverPos() {
		return receiverPos;
	}

	public CinemaPlayer player() {
		return player;
	}

	/** Number of 5.1 channels currently routed to physical linked speakers. */
	public int physicalChannels() {
		return physicalChannels;
	}

	/** Number of physical linked speakers currently driving direct sources. */
	public int physicalSpeakers() {
		return physicalSpeakers;
	}

	/** Number of published single-edge diffraction early taps. */
	public int diffractionTapCount() {
		return diffractionTaps.size();
	}

	/** Current direct-source count in the engine. */
	public int directSources() {
		CinemaAudioEngine engine = audio;
		return engine == null ? 0 : engine.directSourceCount();
	}

	/** Current reflection-source count in the engine. */
	public int reflectionSources() {
		CinemaAudioEngine engine = audio;
		return engine == null ? 0 : engine.reflectionSourceCount();
	}

	/** RIR direct-path diagnostics, or {@code null} when the engine is not running. */
	public CinemaAudioEngine.RirDiagnostics rirDiagnostics() {
		CinemaAudioEngine engine = audio;
		return engine == null ? null : engine.rirDiagnostics();
	}

	/** Clears the direct RIR convolution history; used by {@code /cinema_rir reset}. */
	public void resetRirDirect() {
		CinemaAudioEngine engine = audio;
		if (engine != null) {
			engine.resetRirDirect();
		}
	}

	/** Debug summary of the late-RIR worker, or {@code null} without an engine. */
	public String lateRirStatus() {
		CinemaAudioEngine engine = audio;
		return engine == null ? null : engine.lateRirStatus();
	}

	/**
	 * World-space acoustic centers in the engine's direct-source order.
	 * The ARD low solver must use the same order as the playback low path.
	 */
	public java.util.List<net.minecraft.world.phys.Vec3> directSourcePositions() {
		java.util.List<net.minecraft.world.phys.Vec3> result =
			new java.util.ArrayList<>();
		float[][] positions = physicalSpeakerWorldPositions;
		if (positions == null) {
			return result;
		}
		for (float[] position : positions) {
			if (position != null && position.length >= 3) {
				result.add(new net.minecraft.world.phys.Vec3(position[0],
					position[1], position[2]));
			}
		}
		return result;
	}

	/** Installs per-source low RIRs for the R3 low path. */
	public void setLowRirSet(LowRirSet set) {
		CinemaAudioEngine engine = audio;
		if (engine != null) {
			engine.setLowRirSet(set);
		}
	}

	public String lowFrequencyStatus() {
		CinemaAudioEngine engine = audio;
		return engine == null ? null : engine.lowFrequencyStatus();
	}

	/** Dumps the current unified late tap list for offline rebuilding. */
	/** Dumps the current unified late tap list for offline rebuilding. */
	public String dumpLateRir() {
		CinemaAudioEngine engine = audio;
		if (engine == null) {
			return null;
		}
		String path = engine.dumpLateRir("cinema_ir");
		if (path == null) {
			return null;
		}
		IrAcousticSnapshot snapshot = irSnapshot();
		if (snapshot != null) {
			dumpIrSnapshot(snapshot, java.nio.file.Path.of(path));
		}
		return path;
	}

	/**
	 * Writes the exact acoustic snapshot used by one offline IR export, plus
	 * the RT solver input. Keeping this next to the exported WAV makes the
	 * offline probe reproduce the same engine state instead of a snapshot taken
	 * several seconds earlier.
	 */
	public void dumpIrSnapshot(IrAcousticSnapshot snapshot,
							   java.nio.file.Path directory) {
		if (snapshot == null || directory == null) {
			return;
		}
		try {
			LateRirSnapshotDump.write(snapshot, directory);
		} catch (java.io.IOException e) {
			CinemaLog.warn(CinemaLog.AUDIO,
				"cinema_ir: snapshot dump failed: {}", e.toString());
		}
		dumpRtInput(directory);
	}

	private void dumpRtInput(java.nio.file.Path directory) {
		Vec3 rtListener = tapListener != null ? tapListener
			: lastLatePathListener;
		if (rtGrid == null || rtListener == null) {
			return;
		}
		try {
			CinemaClientConfig config = CinemaClientConfig.get();
			RtSolverDump.write(directory, rtGrid, rtListener,
				physicalSpeakerWorldPositions, physicalSpeakerChannels,
				physicalSpeakerGains, config.rayTraceRays(),
				config.rayTraceBounces(), config.rayTraceAccumulation(),
				RT_MIN_ORDER, RT_MAX_DISTANCE_METERS,
				(float) AcousticScale.blocksToMeters(1.0),
				HighFrequencyBands.airAttenuationNepersPerMeter(
					config.airTemperatureC(), config.airHumidityPercent(),
					AirAbsorption.REFERENCE_PRESSURE_KPA));
		} catch (java.io.IOException e) {
			CinemaLog.warn(CinemaLog.AUDIO,
				"cinema_ir: RT input dump failed: {}", e.toString());
		}
	}


	public void setR3LowGainDb(float db) {
		CinemaAudioEngine engine = audio;
		if (engine != null) {
			engine.setR3LowGainDb(db);
		}
	}

	public void setLowCalibrationGain(float gain) {
		CinemaAudioEngine engine = audio;
		if (engine != null) {
			engine.setLowCalibrationGain(gain);
		}
	}

	/** Current output-limiter gain reduction in dB, or {@code 0} when idle. */
	public float limiterReductionDb() {
		CinemaAudioEngine engine = audio;
		return engine == null ? 0.0f : engine.limiterReductionDb();
	}

	/** Receiver volume plus the value the mixer is actually using. */
	public String volumeStatus() {
		CinemaAudioEngine engine = audio;
		String engineText = engine == null ? "no engine"
			: String.format(java.util.Locale.ROOT,
				"engine master %.4f%s, limiter -%.1f dB",
				engine.masterGainLinear(),
				engine.masterMuted() ? " muted" : "",
				engine.limiterReductionDb());
		return String.format(java.util.Locale.ROOT,
			"%.1f dBFS (linear %.4f, muted=%s), %s",
			AvReceiverBlockEntity.linearToDb(lastVolume), lastVolume,
			lastMuted, engineText);
	}

	/** Remaining seek cooldown in milliseconds, or {@code 0} when seek is available. */
	public long seekCooldownRemainingMillis() {
		return Math.max(0L, seekCooldownUntilMillis - System.currentTimeMillis());
	}

	/**
	 * Applies receiver volume/mute to the local player and remembers the value
	 * for the offline IR snapshot (null player during a restart is fine).
	 */
	private void applyVolume(AvReceiverBlockEntity receiver) {
		float volume = receiver.volume();
		boolean muted = receiver.isMuted();
		if (Math.abs(volume - lastVolume) > 1.0e-4f || muted != lastMuted) {
			CinemaLog.info(CinemaLog.RECEIVER,
				"{}: volume {} dBFS (linear {}, muted={}) -> engine",
				receiverPos.toShortString(), receiver.volumeDb(), volume, muted);
		}
		lastVolume = volume;
		lastMuted = muted;
		if (player != null) {
			player.setVolume(lastVolume, lastMuted);
		}
	}

	/**
	 * Read-only acoustic state for {@code /cinema_ir}: the exact direct layout
	 * and taps last pushed into the engine, plus volume, limiter and wet-gain
	 * settings. Returns {@code null} before the receiver owns an audio engine.
	 * Must be called on the client thread.
	 */
	public IrAcousticSnapshot irSnapshot() {
		CinemaAudioEngine engine = audio;
		if (engine == null) {
			return null;
		}
		WetLayout.Layout wet = lastWetLayout;
		int wetCount = wet == null ? 0 : wet.pointCount();
		float[][] wetPositions = wet == null ? new float[0][] : wet.positions();
		int[] wetLfe = wet == null ? new int[0] : wet.lfeIndices();
		CinemaClientConfig config = CinemaClientConfig.get();
		SpatialRir directRir = CinemaAudioEngine.rirEngineEnabled()
			? engine.exportDirectRir() : null;
		LegacyTapBaker.BakedMatrix lateMatrix =
			CinemaAudioEngine.lateRirEnabled() ? engine.exportLateMatrix()
				: null;
		SpatialRir lowRir = CinemaAudioEngine.r3LowEnabled()
			? engine.exportLowRir() : null;
		return new IrAcousticSnapshot(engineSourceChannels, enginePositions,
			engineGains, engineFilters, engineOcclusionGains,
			engineLateSendGains, engineDelays, currentReflectionSources,
			wetCount, wetPositions, wetLfe, engineLateTaps,
			engineLateMaxDelaySeconds, engineLateMinGain,
			engineLateSettings.wetGainDb(),
			engineLateSettings.lateMatrixGainDb(),
			engineLateSettings.enabled(),
			config.limiterEnabled(), (float) config.limiterCeilingDb(),
			config.limiterReleaseSeconds(), lastVolume, lastMuted,
			directRir, lateMatrix, lowRir,
			lowRir == null ? 0 : engine.exportLowGlobalShift(),
			lowRir == null ? 1.0f
				: engine.r3LowGainLinear() * engine.lowCalibrationGainLinear(),
			CinemaAudioEngine.R3_CROSSOVER_HZ, lowRir != null);
	}

	/**
	 * Reconciles the local player with the receiver state. Returns {@code false}
	 * when the receiver is stopped and this proxy should be removed.
	 */
	boolean sync(ClientLevel level, AvReceiverBlockEntity receiver) {
		if (receiver.state() == AvReceiverBlockEntity.State.STOPPED || receiver.mediaKey().isEmpty()) {
			close();
			return false;
		}
		boolean mediaChanged = !receiver.mediaKey().equals(mediaKey)
			|| receiver.mediaSize() != mediaSize
			|| !receiver.mediaSha256().equals(mediaSha256);
		if (mediaChanged) {
			closePlayerForRestart(expectedPosition(level, receiver));
			mediaKey = receiver.mediaKey();
			mediaSize = receiver.mediaSize();
			mediaSha256 = receiver.mediaSha256();
			failedKey = "";
			lastMissingLogMillis = 0L;
			missing = false;
			clockAligned = false;
			clockOffset = 0.0;
			lastExpectedSeconds = Double.NaN;
		}
		if (player == null && !open(level, receiver)) {
			return true;
		}
		updateChannelLayout(level, receiver);
		if (player.error() != null) {
			CinemaLog.warn(CinemaLog.RECEIVER, "{}: playback failed for {}: {}",
				receiverPos.toShortString(), mediaKey, player.error().toString());
			closePlayer();
			failedKey = mediaKey;
			failedAtMillis = System.currentTimeMillis();
			return true;
		}
		if (Minecraft.getInstance().isPaused()) {
			// The integrated server (and therefore the receiver clock) is frozen
			// while the pause menu is open. Pause the local decoder too, otherwise
			// the drift check restarts the player in a loop.
			player.setPaused(true);
			return true;
		}
		if (receiver.state() == AvReceiverBlockEntity.State.PAUSED) {
			player.setPaused(true);
		} else {
			player.setPaused(false);
			// Always advance the expected-position tracker, even while a seek
			// is settling. Otherwise the stale value looks like a fresh server
			// seek when the grace period ends and creates a restart loop.
			double expected = expectedPosition(level, receiver);
			boolean jumped = !Double.isNaN(lastExpectedSeconds)
				&& Math.abs(expected - lastExpectedSeconds) > 0.5;
			lastExpectedSeconds = expected;
			long nowMillis = System.currentTimeMillis();
			if (!Double.isNaN(pendingSeekSeconds) && nowMillis >= seekCooldownUntilMillis
				&& !player.isSeeking()) {
				double target = pendingSeekSeconds;
				pendingSeekSeconds = Double.NaN;
				restartAt(level, receiver, target);
				if (player != null) {
					applyVolume(receiver);
				}
				return true;
			}
			if (jumped) {
				if (nowMillis < seekCooldownUntilMillis || player.isSeeking()) {
					// Coalesce a burst of seek clicks into one restart, or wait
					// for an in-flight seek worker to finish.
					pendingSeekSeconds = expected;
					return true;
				}
				// A new server seek can arrive while the previous restart is
				// still inside its settle window. Apply it now instead of
				// swallowing it and leaving the old audio playing until the
				// grace period expires.
				restartAt(level, receiver, expected);
				if (player != null) {
					applyVolume(receiver);
				}
				return true;
			}
			if (player.isSeeking() || nowMillis < seekGraceUntilMillis) {
				// The seek worker is still draining the old decoders/audio, or
				// the newly started decoder has not reached the target clock
				// yet. Do not run drift correction against an intermediate clock.
				applyVolume(receiver);
				return true;
			}
			boolean starting = player.presentedFrames() == 0
				&& System.currentTimeMillis() - openedAtMillis < 10_000L;
			if (!starting) {
				if (!clockAligned) {
					double offset = player.positionSeconds() - expected;
					if (Math.abs(offset) > 30.0) {
						restartAt(level, receiver, expected);
						if (player == null) {
							return true;
						}
					} else {
						clockOffset = offset;
						clockAligned = true;
					}
				}
				if (clockAligned
					&& Math.abs(player.positionSeconds() - (expected + clockOffset)) > MAX_DRIFT_SECONDS) {
					restartAt(level, receiver, expected);
					if (player == null) {
						return true;
					}
				}
			}
		}
		applyVolume(receiver);
		return true;
	}

	public void presentFrame() {
		if (player != null) {
			player.presentFrame();
		}
	}

	public void close() {
		closePlayer();
		if (audio != null) {
			audio.close();
			audio = null;
		}
		if (rtTracer != null) {
			rtTracer.close();
			rtTracer = null;
		}
		cudaSpecularPath.close();
		rtGrid = null;
		rtGridRoomVersion = Long.MIN_VALUE;
		rtBuild = null;
		rtBins = null;
		rtRestartPending = false;
		rtPassSerial = 0L;
		if (textureRegistered) {
			Minecraft.getInstance().getTextureManager().release(textureId);
			textureRegistered = false;
		}
		mediaKey = "";
		mediaSize = -1L;
		mediaSha256 = "";
		missing = false;
		clockAligned = false;
		clockOffset = 0.0;
		seekGraceUntilMillis = 0L;
		seekCooldownUntilMillis = 0L;
		pendingSeekSeconds = Double.NaN;
		lastExpectedSeconds = Double.NaN;
		physicalChannels = 0;
		physicalSpeakers = 0;
		lastReflectionUpdateMillis = 0L;
		lastLateReflectionUpdateMillis = 0L;
		lastLateReflectionLogMillis = 0L;
		lastReflectionRoomVersion = Long.MIN_VALUE;
		lastReflectionListener = null;
		reflectionFilters.clear();
		sourceFilterCache.clear();
		lastReflectionLogCount = -1;
		lastReflectionLogMillis = 0L;
		lastWetLayoutLogMillis = 0L;
		Arrays.fill(latePathRequests, null);
		latePathCandidates.clear();
		latePathNextSource = 0;
		latePathSession = null;
		latePathRequest = null;
		latePathTaps = List.of();
		premiumOrder2Sources = List.of();
		currentReflectionSources = List.of();
		premiumReflectionFilters.clear();
		currentLateTaps = List.of();
		rtTailProfile = null;
		gpuSpecularLateTaps = List.of();
		diffractionTaps = List.of();
		rtEarlyTaps = List.of();
		rtEarlyReady = false;
		scatterTaps = List.of();
		diffuseRayTaps = List.of();
		order2RayTaps = List.of();
		firstOrderScatter = List.of();
		order2Scatter = List.of();
		scatterRayBudget.clear();
		wetLayoutBuilder.clear();
		scatterTapsAboveDelay = 0;
		scatterEnergy = 0.0;
		lastLatePathListener = null;
		lastLatePathSample = null;
		lastLatePathSampleMillis = 0L;
		lastLatePathMoveMillis = 0L;
		latePathMoveEma = 0.0;
		latePathRequestRoomVersion = Long.MIN_VALUE;
		latePathBuildActive = false;
		publishedOrder = PUBLISHED_ORDER_NONE;
		latePathBuildStartMillis = 0L;
		latePathBuildNanos = 0L;
		latePathDelayRejected = 0;
		lastLateReflectionEnabled = false;
		lastScatteringEnabled = false;
		lastLateMaterialEq = false;
		lastRayTracingEnabled = false;
		debugListener = null;
		debugForward = null;
		debugLevel = null;
		tapListener = null;
		tapForward = null;
		debugSources = List.of();
		if (audio != null) {
			engineTaps(List.of());
		}
	}

	private void closePlayer() {
		if (player != null) {
			player.close();
			player = null;
		}
	}

	private void closePlayerForRestart(double nextStartSeconds) {
		if (player != null) {
			player.closeForRestart(nextStartSeconds);
			player = null;
		}
	}

	private boolean open(ClientLevel level, AvReceiverBlockEntity receiver) {
		if (mediaKey.equals(failedKey) && System.currentTimeMillis() - failedAtMillis < FAILURE_RETRY_MILLIS) {
			return false;
		}
		Path file;
		try {
			file = MediaLibrary.resolve(mediaKey);
		} catch (IOException e) {
			reportMissing(e.getMessage());
			return false;
		}
		if (!Files.isRegularFile(file)) {
			reportMissing("missing: " + mediaKey);
			return false;
		}
		double expected = expectedPosition(level, receiver);
		if (!openAt(file, receiver, expected)) {
			return false;
		}
		missing = false;
		CinemaLog.info(CinemaLog.RECEIVER, "{}: opened {} at {} s",
			receiverPos.toShortString(), mediaKey, String.format("%.2f", expected));
		return true;
	}

	private void restartAt(ClientLevel level, AvReceiverBlockEntity receiver, double expected) {
		long seekStartedNanos = System.nanoTime();
		long now = System.currentTimeMillis();
		seekGraceUntilMillis = now + SEEK_COOLDOWN_MILLIS + 1_000L;
		seekCooldownUntilMillis = now + SEEK_COOLDOWN_MILLIS;
		pendingSeekSeconds = Double.NaN;
		Path file;
		try {
			file = MediaLibrary.resolve(mediaKey);
		} catch (IOException e) {
			reportMissing(e.getMessage());
			closePlayer();
			return;
		}
		// In-place seek is disabled until its decoder/clock state machine is
		// proven stable. Keep the full player restart, but retain the audio
		// engine's source pool so seek does not rebuild the audio backend.
		closePlayerForRestart(expected);
		if (openAt(file, receiver, expected)) {
			CinemaLog.info(CinemaLog.RECEIVER, "{}: resynced {} to {} s in {} ms",
				receiverPos.toShortString(), mediaKey, String.format("%.2f", expected),
				(System.nanoTime() - seekStartedNanos) / 1_000_000L);
		}
	}

	private boolean openAt(Path file, AvReceiverBlockEntity receiver, double expected) {
		try {
			player = CinemaPlayer.open(Minecraft.getInstance(), file, expected,
				audioEngine(), textureId, texture);
		} catch (Exception e) {
			failedKey = mediaKey;
			failedAtMillis = System.currentTimeMillis();
			CinemaLog.warn(CinemaLog.RECEIVER, "{}: could not open {}: {}",
				receiverPos.toShortString(), mediaKey, e.getMessage());
			return false;
		}
		applyVolume(receiver);
		player.setPaused(receiver.state() == AvReceiverBlockEntity.State.PAUSED);
		openedAtMillis = System.currentTimeMillis();
		clockAligned = false;
		clockOffset = 0.0;
		return true;
	}

	/** One OpenAL context per receiver; reused across seeks, closed with the proxy. */
	private CinemaAudioEngine audioEngine() {
		if (audio == null) {
			audio = new CinemaAudioEngine();
			audio.start();
			LowRirSet low = LowRirDebugStore.getSet();
			if (low != null) {
				audio.setLowRirSet(low);
			}
		}
		return audio;
	}

	private void reportMissing(String reason) {
		missing = true;
		failedKey = mediaKey;
		long now = System.currentTimeMillis();
		if (lastMissingLogMillis == 0L || now - lastMissingLogMillis >= MISSING_LOG_INTERVAL_MILLIS) {
			lastMissingLogMillis = now;
			CinemaLog.warn(CinemaLog.RECEIVER, "{}: media unavailable: {}",
				receiverPos.toShortString(), reason);
		}
	}

	/**
	 * The listener is always the local player's actual ears and head direction.
	 * There is no Seat/sweet-spot calibration and no screen-locked correction:
	 * walking or looking away therefore keeps the physical speaker directions
	 * correct instead of re-centering the sound field on a fixed seat.
	 *
	 * <p>Every linked speaker gets its own direct source, so one 5.1 channel can
	 * drive several physical speakers. Reflections and the late bus currently
	 * use the nearest anchor speaker per channel.
	 */
	void updateChannelLayout(ClientLevel level, AvReceiverBlockEntity receiver) {
		CinemaAudioEngine engine = audio;
		if (engine == null) {
			return;
		}
		Minecraft client = Minecraft.getInstance();
		Vec3 listener;
		Vec3 forward;
		if (client.player != null) {
			listener = client.player.getEyePosition();
			// Use the view yaw directly. The horizontal part of getLookAngle()
			// collapses near straight up/down, which used to snap the whole
			// listener frame to north while the player was pitching the view.
			float yaw = (float) Math.toRadians(client.player.getViewYRot(1.0f));
			forward = new Vec3(-Math.sin(yaw), 0.0, Math.cos(yaw));
		} else {
			listener = Vec3.atCenterOf(receiver.getBlockPos()).add(0.0, 1.5, 0.0);
			forward = new Vec3(0.0, 0.0, -1.0);
		}
		if (forward.lengthSqr() < 1.0e-4) {
			forward = new Vec3(0.0, 0.0, -1.0);
		} else {
			forward = forward.normalize();
		}

		CinemaClientConfig config = CinemaClientConfig.get();
		engine.setLimiterSettings(config.limiterEnabled(),
			(float) config.limiterCeilingDb(),
			config.limiterReleaseSeconds());
		boolean airAbsorption = config.airAbsorption();
		double temperatureC = config.airTemperatureC();
		double humidityPercent = config.airHumidityPercent();
		double pressureKpa = AirAbsorption.REFERENCE_PRESSURE_KPA;
		List<SpeakerRoute> candidates = new ArrayList<>();
		for (BlockPos pos : receiver.speakerTargets()) {
			if (!level.isLoaded(pos)) {
				continue;
			}
			BlockEntity blockEntity = level.getBlockEntity(pos);
			if (!(blockEntity instanceof SpeakerBlockEntity speaker)) {
				continue;
			}
			int channel = speaker.role().ordinal() - 1;
			if (channel < 0 || channel >= CinemaAudioEngine.CHANNELS) {
				continue;
			}
			Vec3 center = speaker.acousticFrontPosition();
			Vec3 relative = center.subtract(listener);
			double distanceSqr = relative.lengthSqr();
			if (distanceSqr < 0.01) {
				continue;
			}
			candidates.add(buildSpeakerRoute(level, speaker, channel, listener,
				forward, config, airAbsorption, temperatureC, humidityPercent,
				pressureKpa, center, relative, distanceSqr));
		}

		SpeakerRoute[] anchors = selectAnchors(candidates);
		int physicalCap = CinemaAudioEngine.MAX_DIRECT_SOURCES;
		List<SpeakerRoute> selected = selectRoutes(candidates, anchors, physicalCap);
		int directCount = selected.size();
		float[][] positions = new float[directCount][];
		float[] gains = new float[directCount];
		MinimumPhaseFir[] filters = new MinimumPhaseFir[directCount];
		float[] occlusionGains = new float[directCount];
		float[] lateSendGains = new float[directCount];
		float[] directDelays = new float[directCount];
		double[] directAmplitudes = new double[directCount];
		int[] sourceChannels = new int[directCount];
		double minDistanceMeters = Double.POSITIVE_INFINITY;
		for (SpeakerRoute route : selected) {
			minDistanceMeters = Math.min(minDistanceMeters, route.distanceMeters());
		}
		if (!Double.isFinite(minDistanceMeters)) {
			minDistanceMeters = 0.0;
		}
		double maxDirectDelay = CinemaAudioEngine.historySafeDelaySeconds();
		Map<String, Double> delaysBySource = new HashMap<>();
		int index = 0;
		for (SpeakerRoute route : selected) {
			positions[index] = route.position();
			gains[index] = route.gain();
			filters[index] = route.filter();
			occlusionGains[index] = route.occlusionGain();
			lateSendGains[index] = route.lateSendGain();
			sourceChannels[index] = route.channel();
			// Extra flight time relative to the nearest selected speaker. The
			// nearest speaker keeps t=0, so the media/A-V offset is unchanged.
			double delay = DirectPropagationDelay.seconds(route.distanceMeters(),
				minDistanceMeters, DirectPropagationDelay.SPEED_OF_SOUND,
				maxDirectDelay);
			directDelays[index] = (float) delay;
			delaysBySource.put(sourceKey(route.speaker()), (double) directDelays[index]);
			directAmplitudes[index] = route.gain() * route.occlusionGain()
				/ Math.max(1.0, route.distanceMeters());
			index++;
		}
		directDelayBySource.clear();
		directDelayBySource.putAll(delaysBySource);
		directReferencePower = LateReflectionAudibility.directPower(
			directAmplitudes);

		float[][] speakerPositions = new float[selected.size()][];
		int[] speakerChannels = new int[selected.size()];
		float[][] speakerWorldPositions = new float[selected.size()][];
		SpeakerDataProfile[] speakerProfiles =
			new SpeakerDataProfile[selected.size()];
		Vec3[] speakerFronts = new Vec3[selected.size()];
		Vec3[] speakerForwards = new Vec3[selected.size()];
		SubwooferBand[] speakerBands = new SubwooferBand[selected.size()];
		float[] speakerTrims = new float[selected.size()];
		for (int i = 0; i < selected.size(); i++) {
			SpeakerRoute route = selected.get(i);
			speakerPositions[i] = route.position();
			speakerChannels[i] = route.channel();
			SpeakerBlockEntity speaker = route.speaker();
			Vec3 front = speaker.acousticFrontPosition();
			speakerWorldPositions[i] = new float[]{
				(float) front.x, (float) front.y, (float) front.z};
			SpeakerDataProfile profile = speakerProfile(speaker);
			speakerProfiles[i] = profile;
			speakerFronts[i] = front;
			speakerForwards[i] = speaker.acousticForward();
			speakerBands[i] = subwooferBand(speaker, profile);
			speakerTrims[i] = speakerGain(speaker);
		}
		int routed = 0;
		for (SpeakerRoute anchor : anchors) {
			if (anchor != null) {
				routed++;
			}
		}
		physicalChannels = routed;
		physicalSpeakers = selected.size();
		physicalSpeakerPositions = speakerPositions;
		physicalSpeakerWorldPositions = speakerWorldPositions;
		physicalSpeakerChannels = speakerChannels;
		physicalSpeakerDirectDelays = directDelays.clone();
		physicalSpeakerProfiles = speakerProfiles;
		physicalSpeakerFronts = speakerFronts;
		physicalSpeakerForwards = speakerForwards;
		physicalSpeakerSubwoofers = speakerBands;
		physicalSpeakerGains = speakerTrims;
		engineSourceChannels = sourceChannels;
		enginePositions = positions;
		engineGains = gains;
		engineFilters = filters;
		engineOcclusionGains = occlusionGains;
		engineLateSendGains = lateSendGains;
		engineDelays = directDelays;
		engine.setChannelLayout(sourceChannels, positions, gains, filters,
			occlusionGains, lateSendGains, directDelays);
		updateLateReflection(selected, config);
		updateReflections(level, listener, forward, selected, config);
		stepLatePhase(level, listener, forward, config);
		updateReflectionOrientation(listener, forward);
	}

	private SpeakerRoute buildSpeakerRoute(ClientLevel level,
										   SpeakerBlockEntity speaker,
										   int channel, Vec3 listener,
										   Vec3 forward,
										   CinemaClientConfig config,
										   boolean airAbsorption,
										   double temperatureC,
										   double humidityPercent,
										   double pressureKpa, Vec3 center,
										   Vec3 relative,
										   double distanceSqr) {
		float[] position = toListenerSpace(relative, forward);
		SpeakerDirectivityService.Angles angles = SpeakerDirectivityService.angles(
			center, speaker.acousticForward(), listener);
		double distanceMeters = AcousticScale.blocksToMeters(
			Math.sqrt(distanceSqr));
		OcclusionResult occlusion = OcclusionScanner.scan(level, center, listener);
		SpeakerDataProfile profile = speakerProfile(speaker);
		SubwooferBand subwooferBand = subwooferBand(speaker, profile);
		CommonAcousticFirProfile firProfile = CommonAcousticFirProfile.direct(
			profile, angles.horizontal(), angles.vertical(), distanceMeters,
			airAbsorption, temperatureC, humidityPercent, pressureKpa,
			occlusion, subwooferBand);
		MinimumPhaseFir filter = sourceFilter(speaker.getBlockPos(), firProfile);
		double directSourceGain = Math.min(MAX_CHANNEL_GAIN,
			Math.max(0.0, speakerGain(speaker) * overallGain(firProfile)));
		double referenceHz = CommonAcousticFirDesigner.referenceHz(firProfile);
		double relativeDirectivity = profile == null ? 1.0
			: Math.pow(10.0, profile.gainDb(angles.horizontal(),
				angles.vertical(), referenceHz) / 20.0);
		double powerIntegral = profile == null ? 4.0 * Math.PI
			: profile.directivityPowerIntegral(referenceHz);
		double lateSendGain = directSourceGain
			/ Math.max(1.0e-4, relativeDirectivity)
			* Math.sqrt(powerIntegral);
		return new SpeakerRoute(speaker, channel, position,
			(float) directSourceGain, filter, (float) occlusion.linearGain(),
			(float) Math.min(MAX_LATE_SEND_GAIN, Math.max(0.0, lateSendGain)),
			distanceSqr, distanceMeters);
	}

	private MinimumPhaseFir sourceFilter(BlockPos key,
										 CommonAcousticFirProfile profile) {
		MinimumPhaseFir design = CommonAcousticFirService.get(profile);
		if (design != null) {
			if (key != null) {
				sourceFilterCache.put(key, design);
			}
			return design;
		}
		return key == null ? MinimumPhaseFir.FLAT
			: sourceFilterCache.getOrDefault(key, MinimumPhaseFir.FLAT);
	}

	private static SpeakerRoute[] selectAnchors(List<SpeakerRoute> candidates) {
		SpeakerRoute[] anchors = new SpeakerRoute[CinemaAudioEngine.CHANNELS];
		for (SpeakerRoute route : candidates) {
			SpeakerRoute current = anchors[route.channel()];
			if (current == null || route.distanceSqr() < current.distanceSqr()) {
				anchors[route.channel()] = route;
			}
		}
		return anchors;
	}

	private static List<SpeakerRoute> selectRoutes(
		List<SpeakerRoute> candidates, SpeakerRoute[] anchors, int cap) {
		if (candidates.size() <= cap) {
			return candidates;
		}
		List<SpeakerRoute> selected = new ArrayList<>(cap);
		Set<SpeakerRoute> chosen = new HashSet<>();
		// Put one anchor per channel first. This also gives the engine a stable
		// per-channel reference position for the wet sources.
		for (SpeakerRoute anchor : anchors) {
			if (anchor != null && selected.size() < cap && chosen.add(anchor)) {
				selected.add(anchor);
			}
		}
		List<SpeakerRoute> rest = new ArrayList<>(candidates);
		rest.sort(Comparator.comparingDouble(SpeakerRoute::distanceSqr));
		for (SpeakerRoute route : rest) {
			if (selected.size() >= cap) {
				break;
			}
			if (chosen.add(route)) {
				selected.add(route);
			}
		}
		return selected;
	}

	/**
	 * Computes the room-constant calibration for the geometric late-reflection
	 * bus. The bus taps already carry path gain, speaker trim and reflection
	 * FIR level; this method only supplies the wet-source gain offset. The
	 * source-power calibration is retained from the former FDN path so removing
	 * the FDN does not change the geometric late-bus loudness.
	 */
	private void updateLateReflection(List<SpeakerRoute> routes,
									  CinemaClientConfig config) {
		CinemaAudioEngine engine = audio;
		if (engine == null) {
			return;
		}
		long now = System.currentTimeMillis();
		if (now - lastLateReflectionUpdateMillis
			< config.lateReflectionUpdateMillis()) {
			return;
		}
		lastLateReflectionUpdateMillis = now;
		RoomAcousticSnapshot snapshot = AcousticScene.snapshot();
		AcousticRoom room = snapshot == null ? null : snapshot.room();
		double[] directGains = new double[CinemaAudioEngine.CHANNELS];
		double[] powerGains = new double[CinemaAudioEngine.CHANNELS];
		double[] distances = new double[CinemaAudioEngine.CHANNELS];
		Arrays.fill(distances, Double.MAX_VALUE);
		for (SpeakerRoute route : routes) {
			int channel = route.channel();
			directGains[channel] += route.gain() * route.occlusionGain();
			powerGains[channel] += route.lateSendGain() * route.occlusionGain();
			double distance = AcousticScale.blocksToMeters(
				Math.sqrt(route.distanceSqr()));
			if (distance < distances[channel]) {
				distances[channel] = distance;
			}
		}
		List<LateReflectionTarget.Source> sources = new ArrayList<>();
		for (int channel = 0; channel < CinemaAudioEngine.CHANNELS; channel++) {
			if (distances[channel] == Double.MAX_VALUE) {
				continue;
			}
			sources.add(new LateReflectionTarget.Source(directGains[channel],
				powerGains[channel], distances[channel]));
		}
		LateReflectionTarget.Result target =
			LateReflectionTarget.compute(room, sources);
		LateReflectionSettings settings = new LateReflectionSettings(
			config.lateReverb(), target.sourceGainDb());
		engineLateSettings = settings;
		engine.setLateReflection(settings);
		if (now - lastLateReflectionLogMillis >= 5_000L) {
			lastLateReflectionLogMillis = now;
			CinemaLog.info(CinemaLog.RECEIVER, "{}: order=2..4 reflections R={} m2 "
					+ "rc={} m target={} dB sourceGain={} dB effective={} dB",
				receiverPos.toShortString(),
				formatMetric(target.roomConstant(), "%.1f"),
				formatMetric(target.criticalDistanceMeters(), "%.2f"),
				formatDb(target.targetWetGainDb()),
				formatDb(target.sourceGainDb()),
				formatDb(settings.wetGainDb()));
		}
	}

	private static String formatMetric(double value, String format) {
		return Double.isFinite(value)
			? String.format(java.util.Locale.ROOT, format, value) : "-";
	}

	private static String formatDb(double value) {
		return String.format(java.util.Locale.ROOT, "%+.1f", value);
	}

	/**
	 * Room/order-aware geometric-delay budget. The path bound is
	 * {@code (order + 1) * roomDiagonal / c}; it is clamped by the engine's
	 * history capacity and hard ceiling. Without a usable room box, fall back
	 * to that same hard/history cap instead of rejecting every path.
	 */
	private static ReflectionDelayLimit delayLimit(AcousticRoom room) {
		return ReflectionDelayBudget.forRoom(room,
			CinemaAudioEngine.maxReflectionDelaySeconds(),
			CinemaAudioEngine.historySafeDelaySeconds());
	}

	/**
	 * Recomputes first-order reflection taps at ~5 Hz from the receiver-linked
	 * physical speakers. Flood-fill boundary patches are optional seeds;
	 * speaker-centered rays work without a valid room box. The engine receives
	 * listener-relative image-source positions (not reflection points) and one
	 * 4096-tap FIR carrying the full reflection frequency shape.
	 *
	 * <p>The tap gain already carries {@code sqrt(1-alpha_mid)/max(L,1)} and the
	 * combined broadband occlusion gain. Speaker trim and the FIR's
	 * on-axis/directivity level at 1 kHz are applied here. Air absorption,
	 * material reflection and occlusion low-pass are all inside the same
	 * full-band FIR, so no term is applied twice.
	 */
	private void updateReflections(ClientLevel level, Vec3 listener, Vec3 forward,
								   List<SpeakerRoute> speakers,
								   CinemaClientConfig config) {
		CinemaAudioEngine engine = audio;
		if (engine == null) {
			return;
		}
		debugListener = listener;
		debugForward = forward;
		debugLevel = level;
		long now = System.currentTimeMillis();
		RoomAcousticSnapshot snapshot = AcousticScene.snapshot();
		AcousticRoom room = snapshot == null ? null : snapshot.room();
		long snapshotVersion = snapshot == null ? 0L : snapshot.version();
		long roomVersion = room == null ? 0L : room.reflectionKey();
		ReflectionDelayLimit reflectionLimit = delayLimit(room);
		lateBusRt60Seconds = room == null ? 0.0 : room.rt60MidMeters();
		lateBusMaxDelaySeconds =
			CinemaAudioEngine.maxReflectionDelaySeconds();
		lateBusMaxDelaySeconds = Math.round(lateBusMaxDelaySeconds * 1_000.0)
			/ 1_000.0;
		ReflectionDelayLimit lateDelayLimit =
			ReflectionDelayLimit.constant(lateBusMaxDelaySeconds);
		boolean moved = lastReflectionListener == null
			|| listener.distanceToSqr(lastReflectionListener)
				> thresholdSqrBlocks(config.reflectionMoveThresholdMeters());
		boolean speakerSettingsChanged = updateSpeakerSettingsHash(speakers);
		boolean lateReflectionToggled =
			config.lateReverb() != lastLateReflectionEnabled;
		boolean scatteringToggled =
			config.scatteringEnabled() != lastScatteringEnabled;
		boolean materialEqToggled =
			config.lateMaterialEq() != lastLateMaterialEq;
		boolean rayTracingToggled =
			config.rayTracingEnabled() != lastRayTracingEnabled;
		boolean debugToggled = AvReceiverPlaybackManager.sourceDebugEnabled()
			!= lastSourceDebugEnabled;
		boolean force = roomVersion != lastReflectionRoomVersion
			|| speakerSettingsChanged || lateReflectionToggled
			|| scatteringToggled || materialEqToggled || rayTracingToggled
			|| debugToggled;
		long interval = config.reflectionUpdateMillis();
		if (moved) {
			// Movement can react sooner than a slow user cadence, but never
			// faster than 5-10 Hz; otherwise walking rebuilds every tick.
			interval = Math.max(100L, Math.min(interval, 200L));
		}
		if (now - lastReflectionUpdateMillis < interval && !force) {
			return;
		}
		lateTapsAboveDelay = 0;
		if (lateReflectionToggled) {
			// Rebuild immediately instead of waiting for the 5 Hz timer; this
			// also forces the order-2 taps to republish and avoids a stale or
			// empty late-bus state after the toggle.
			lastLateReflectionEnabled = config.lateReverb();
			lastLatePathListener = null;
			latePathRequestRoomVersion = Long.MIN_VALUE;
		}
		lastScatteringEnabled = config.scatteringEnabled();
		lastLateMaterialEq = config.lateMaterialEq();
		lastRayTracingEnabled = config.rayTracingEnabled();
		if (scatteringToggled || materialEqToggled || rayTracingToggled) {
			// These switches change first-order taps, higher-order scatter,
			// premium FIR material and lazy tap filters, so discard the steady
			// late-path build and republish from order 2 in this update.
			resetLatePathBuild();
			premiumOrder2Sources = List.of();
			lastLatePathListener = null;
			latePathRequestRoomVersion = Long.MIN_VALUE;
		}
		if (speakerSettingsChanged) {
			// Speaker level/profile gain is baked into the premium sources and
			// late-bus taps. Invalidate the steady-state order-2 build so the
			// next update republishes it with the new gain and delay cap.
			resetLatePathBuild();
			premiumOrder2Sources = List.of();
			latePathRequestRoomVersion = Long.MIN_VALUE;
			lastLatePathListener = null;
		}
		lastReflectionUpdateMillis = now;
		lastReflectionRoomVersion = roomVersion;
		lastReflectionListener = listener;
		lastSourceDebugEnabled = AvReceiverPlaybackManager.sourceDebugEnabled();
		long updateStart = System.nanoTime();
		tapListener = listener;
		tapForward = forward;
		Set<String> previousKeys = new HashSet<>(reflectionFilters.keySet());

		List<AcousticSurface> seeds = room == null
			? List.of() : room.reflectionSurfaces();
		double temperatureC = config.airTemperatureC();
		double humidityPercent = config.airHumidityPercent();
		double pressureKpa = AirAbsorption.REFERENCE_PRESSURE_KPA;
		List<LateReflectionBus.Tap> gpuSpecular = List.of();
		if (rtGrid != null && room != null && room.valid()
			&& CudaSpecularPath.available()) {
			List<CudaSpecularSolver.Speaker> gpuSpeakers =
				new ArrayList<>(physicalSpeakerWorldPositions.length);
			List<Integer> gpuSpeakerIndices =
				new ArrayList<>(physicalSpeakerWorldPositions.length);
			for (int i = 0; i < physicalSpeakerWorldPositions.length; i++) {
				float[] position = physicalSpeakerWorldPositions[i];
				int channel = physicalSpeakerChannels != null
					&& i < physicalSpeakerChannels.length
					? physicalSpeakerChannels[i] : i;
				if (position == null || channel < 0) {
					continue;
				}
				gpuSpeakers.add(new CudaSpecularSolver.Speaker(position[0],
					position[1], position[2], channel,
					i < physicalSpeakerGains.length
						? physicalSpeakerGains[i] : 1.0f));
				gpuSpeakerIndices.add(i);
			}
			int[] gpuPhysical = gpuSpeakerIndices.stream()
				.mapToInt(Integer::intValue).toArray();
			gpuSpecular = cudaSpecularPath.solve(rtGrid, seeds, listener,
				gpuSpeakers, roomVersion,
				(float) Math.min(0.30, lateDelayLimit.maxDelaySeconds(3)),
				1.0e-5f, temperatureC, humidityPercent, pressureKpa,
				(speaker, x, y, z, pathMeters, material) -> {
					int physical = speaker >= 0 && speaker < gpuPhysical.length
						? gpuPhysical[speaker] : -1;
					return rtSpeakerDirectivity(physical,
						new Vec3(x, y, z), pathMeters, material, config);
				});
		}
		boolean gpuSpecularActive = !gpuSpecular.isEmpty()
			&& config.lateReverb();
		gpuSpecularLateTaps = gpuSpecularActive
			? gpuSpecular.stream().filter(tap -> tap.order() >= 2).toList()
			: List.of();
		// S1a: first-order scattering only, and only while the late bus exists.
		// With lateReverb off the diffuse send has no renderer, so bypass the
		// split entirely and keep the pre-S1 specular coefficients. The
		// scatteringEnabled switch is a separate A/B control.
		boolean scatteringEnabled = config.lateReverb()
			&& config.scatteringEnabled();
		scatterTapsAboveDelay = 0;
		scatterEnergy = 0.0;
		ReflectionProbe probe = ReflectionProbe.of(level);
		List<ReflectionTap> taps = new ArrayList<>();
		List<LatePathCandidate> order2Candidates = new ArrayList<>();
		int order2DelayRejected = 0;
		// The incremental order-2 build already covers order 2. Re-solving it
		// inline on every movement tick duplicated that work and showed up as an
		// 8-15 ms render-thread spike at 5-10 Hz. Only the very first publish
		// (empty bus) still uses the inline path so audio does not start with a
		// 1-2 s silent late field.
		boolean lateBuildInFlight = latePathSession != null
			|| order2Publish != null;
		boolean immediateOrder2 = config.lateReverb()
			&& publishedOrder < PUBLISHED_ORDER_MIRROR
			&& currentLateTaps.isEmpty() && !lateBuildInFlight;
		Arrays.fill(latePathRequests, null);
		Map<String, SpeakerRoute> routesByKey = new HashMap<>();
		for (int sourceIndex = 0; sourceIndex < speakers.size(); sourceIndex++) {
			SpeakerRoute route = speakers.get(sourceIndex);
			SpeakerBlockEntity speaker = route.speaker();
			int channel = route.channel();
			String sourceKey = sourceKey(speaker);
			routesByKey.put(sourceKey, route);
			Vec3 center = speaker.acousticFrontPosition();
			List<MirrorPlane> planes = MirrorPlaneDiscovery.INSTANCE.discover(
				level, center, roomVersion, seeds);
			if (config.lateReverb() && !gpuSpecularActive) {
				latePathRequests[sourceIndex] = new LatePathRequest(speaker,
					channel, planes, center);
			}
			// First order stays on the exact CPU image solver. GPU specular
			// currently emits orders 2-3 only, so replacing this call with
			// GPU output silently removed all first-order reflections.
			taps.addAll(ImageSourceSolver.solve(planes, channel, sourceKey,
				pointOf(center), pointOf(listener), probe, previousKeys,
				reflectionLimit.maxDelaySeconds(1), scatteringEnabled));
			if (immediateOrder2 && !gpuSpecularActive) {
				ImageSourcePathSolver.SolveStats pathStats =
					ImageSourcePathSolver.solveWithStats(planes, channel, sourceKey,
						pointOf(center), pointOf(listener), probe, 2,
						MAX_FAST_REFLECTION_PATHS, lateDelayLimit,
						scatteringEnabled);
				order2DelayRejected += pathStats.delayRejected();
				for (ReflectionPathTap path : pathStats.paths()) {
					order2Candidates.add(new LatePathCandidate(path, speaker));
				}
			}
		}
		DirectionalPlan firstOrderPlan = planFirstOrderRays(taps, now);
		RayResult firstOrderRays = buildFirstOrderRays(taps, routesByKey, config,
			temperatureC, humidityPercent, pressureKpa, listener, forward,
			firstOrderPlan);
		diffuseRayTaps = firstOrderRays.taps();
		firstOrderScatter = buildFirstOrderScatter(taps, routesByKey, config,
			temperatureC, humidityPercent, pressureKpa, firstOrderPlan,
			firstOrderRays.pathKeys());
		if (immediateOrder2) {
			PathScatterResult result = buildPathScatter(order2Candidates, config,
				temperatureC, humidityPercent, pressureKpa, listener, forward, now);
			order2Scatter = result.contributions();
			order2RayTaps = result.rays();
		}
		if (!lateScatteringEnabled(config)) {
			order2Scatter = List.of();
			order2RayTaps = List.of();
		}
		rebuildScatterTaps(config.lateMaterialEq());
		List<LateReflectionBus.Tap> order2BusTaps = List.of();
		if (immediateOrder2 && !gpuSpecularActive) {
			List<LatePathCandidate> premium2 = selectPremium(order2Candidates, 2,
				MAX_PREMIUM_ORDER2_REFLECTIONS, lateBusMaxDelaySeconds);
			premiumOrder2Sources = buildPremiumSources(premium2, listener, forward,
				config, temperatureC, humidityPercent, pressureKpa);
			order2BusTaps = busTaps(order2Candidates,
				Set.of(), config, temperatureC, humidityPercent, pressureKpa,
				listener, forward, lateDelayLimit);
		}
		if (gpuSpecularActive) {
			premiumOrder2Sources = List.of();
		}
		updateLatePathBus(listener, config, order2BusTaps, roomVersion,
			lateDelayLimit);
		refreshScatterTaps();
		List<ReflectionTap> limited = selectFirstOrderTaps(taps, previousKeys);
		Set<String> currentKeys = new HashSet<>();
		List<ReflectionSource> sources = new ArrayList<>(limited.size());
		List<LateReflectionBus.Tap> earlyTaps =
			new ArrayList<>(limited.size());
		for (ReflectionTap tap : limited) {
			SpeakerRoute route = routesByKey.get(tap.sourceKey());
			if (route == null || tap.gain() <= 0.0) {
				continue;
			}
			SpeakerBlockEntity speaker = route.speaker();
			int channel = route.channel();
			String key = ImageSourceSolver.tapKey(tap);
			currentKeys.add(key);
			Vec3 imageRelative = new Vec3(
				tap.imageSource().x() - listener.x,
				tap.imageSource().y() - listener.y,
				tap.imageSource().z() - listener.z);
			float[] position = toListenerSpace(imageRelative, forward);
			Vec3 reflectionPoint = new Vec3(tap.reflectionPoint().x(),
				tap.reflectionPoint().y(), tap.reflectionPoint().z());
			SpeakerDirectivityService.Angles angles = SpeakerDirectivityService.angles(
				speaker.acousticFrontPosition(), speaker.acousticForward(),
				reflectionPoint);
			SpeakerDataProfile profile = speakerProfile(speaker);
			CommonAcousticFirProfile firProfile = CommonAcousticFirProfile.reflection(
				profile, angles.horizontal(), angles.vertical(),
				AcousticScale.blocksToMeters(tap.pathLength()),
				config.airAbsorption(), temperatureC,
				humidityPercent, pressureKpa, tap.specularMaterial(),
				tap.occlusion(), subwooferBand(speaker, profile));
			MinimumPhaseFir filter = reflectionFilters.get(key);
			MinimumPhaseFir design = CommonAcousticFirService.get(firProfile);
			if (design != null) {
				filter = design;
				reflectionFilters.put(key, design);
			}
			if (filter == null) {
				filter = MinimumPhaseFir.FLAT;
			}
			double gain = tap.gain() * speakerGain(speaker)
				* overallGain(firProfile);
			double delay = tap.delaySeconds() + directDelaySeconds(speaker);
			sources.add(new ReflectionSource(key, channel, position[0],
				position[1], position[2], (float) gain, delay, filter));
			double length = imageRelative.length();
			float[] direction = length > 1.0e-9
				? new float[]{(float) (imageRelative.x / length),
					(float) (imageRelative.y / length),
					(float) (imageRelative.z / length)}
				: new float[]{0.0f, 0.0f, -1.0f};
			double pathMeters = AcousticScale.blocksToMeters(tap.pathLength());
			double damping = Math.max(2_000.0,
				12_000.0 - 150.0 * pathMeters);
			MaterialReflectionFilter materialFilter = config.lateMaterialEq()
				? MaterialReflectionFilter.of(tap.specularMaterial(),
					CinemaAudioEngine.SAMPLE_RATE)
				: MaterialReflectionFilter.FLAT;
			earlyTaps.add(new LateReflectionBus.Tap(channel, delay, gain,
				damping, direction, null, null, "early:" + tap.key(),
				materialFilter, 1, null));
		}
		reflectionFilters.keySet().retainAll(currentKeys);
		earlySpecularTaps = List.copyOf(earlyTaps);
		diffractionTaps = buildDiffractionTaps(listener, config);
		// The unified RIR consumes the exact specular taps directly; the
		// per-source ReflectionSource list remains only as a pre-bake fallback.
		// A 1.5 s matrix is expensive, so publish early-tap changes at the same
		// coarse cadence as the late field instead of every reflection update.
		currentLateTaps = withScatter(currentLateTaps);
		if (gpuSpecularActive && publishedOrder < PUBLISHED_ORDER_MIRROR) {
			// GPU specular owns order 2-3 in this update, so it must satisfy the
			// state transition that the CPU order-2 publish normally provides.
			// Do not clear rtGridFailed here: a grid that is too large or failed
			// to build must stay latched until a real room rebuild succeeds.
			publishedOrder = PUBLISHED_ORDER_MIRROR;
		}
		long matrixNow = System.currentTimeMillis();
		if (matrixNow - lastEarlyMatrixRefreshMillis >= 750L) {
			lastEarlyMatrixRefreshMillis = matrixNow;
			engineTaps(currentLateTaps);
		}
		List<ReflectionSource> allSources = new ArrayList<>(
			sources.size() + premiumOrder2Sources.size());
		// The user-chosen budget priority is direct > premium > first-order
		// > wet ghosts. Publishing premium before first-order makes the audio
		// thread allocate premium slots first when the reflection pool shrinks.
		allSources.addAll(premiumOrder2Sources);
		allSources.addAll(sources);
		specularReflections = List.copyOf(allSources);
		publishReflections();
		double updateMs = (System.nanoTime() - updateStart) / 1.0e6;
		boolean slowUpdate = updateMs >= 8.0;
		if ((allSources.size() != lastReflectionLogCount || slowUpdate)
			&& now - lastReflectionLogMillis >= 5_000L) {
			lastReflectionLogCount = allSources.size();
			lastReflectionLogMillis = now;
			CinemaLog.info(CinemaLog.RECEIVER, "{}: {} reflection taps (first={}, "
					+ "premium(order=2)={}, candidates={}, gpuSpecular={}, "
					+ "surfaces={}, room={}, size={}, lateMaxDelayMs={}, rt60={} s, "
					+ "direct={} dB, "
					+ "busDroppedDelay={}, dropped(order=2)={}, scatterTaps={}, "
					+ "scatterE={}, scatterDropDelay={}, "
					+ "updateMs={})",
				receiverPos.toShortString(), allSources.size(), sources.size(),
				premiumOrder2Sources.size(),
				taps.size(), gpuSpecular.size(), seeds.size(),
				snapshot == null ? "none" : Long.toString(snapshotVersion),
				room == null ? "none"
					: room.sizeLabel() + " (acoustic "
						+ room.acousticSizeLabel() + ")",
				String.format(java.util.Locale.ROOT, "%.1f",
					lateBusMaxDelaySeconds * 1_000.0),
				String.format(java.util.Locale.ROOT, "%.3f", lateBusRt60Seconds),
				String.format(java.util.Locale.ROOT, "%.1f",
					LateReflectionAudibility.amplitudeDb(
						Math.sqrt(directReferencePower))),
				lateTapsAboveDelay, order2DelayRejected,
				scatterTaps.size(),
				String.format(java.util.Locale.ROOT, "%.4f", scatterEnergy),
				scatterTapsAboveDelay,
				updateMs);
		}
	}

	/** Chooses the first-order directional ray budget per source channel. */
	private DirectionalPlan planFirstOrderRays(List<ReflectionTap> taps, long now) {
		Map<Integer, double[]> energies = new HashMap<>();
		Map<Integer, List<ReflectionTap>> groups = new HashMap<>();
		for (ReflectionTap tap : taps) {
			if (tap == null || tap.scatteredGain() <= 0.0) {
				continue;
			}
			int channel = tap.channel();
			double[] sums = energies.computeIfAbsent(channel,
				ignored -> new double[2]);
			sums[0] += tap.gain() * tap.gain();
			sums[1] += tap.scatteredGain() * tap.scatteredGain();
			groups.computeIfAbsent(channel, ignored -> new ArrayList<>()).add(tap);
		}
		Map<String, ScatterRayBudget.Budget> budgets = new HashMap<>();
		Set<String> selected = new HashSet<>();
		for (Map.Entry<Integer, double[]> entry : energies.entrySet()) {
			int channel = entry.getKey();
			double[] sums = entry.getValue();
			ScatterRayBudget.Budget budget = scatterRayBudget.update(
				"1:" + channel, sums[0], sums[1],
				MAX_FIRST_ORDER_RAY_PATHS_PER_CHANNEL, now);
			budgets.put("1:" + channel, budget);
			List<ReflectionTap> group = groups.get(channel);
			if (group == null || budget.rayPaths() <= 0) {
				continue;
			}
			group.sort(Comparator.comparingDouble(
				(ReflectionTap tap) -> tap.scatteredGain()).reversed());
			int count = Math.min(budget.rayPaths(), group.size());
			for (int i = 0; i < count; i++) {
				selected.add(group.get(i).key());
			}
		}
		return new DirectionalPlan(budgets, selected);
	}

	/**
	 * Builds the first-order diffuse contributions. Only active when the late
	 * bus and the A/B scattering switch are both enabled.
	 */
	private List<ScatterContribution> buildFirstOrderScatter(
		List<ReflectionTap> taps, Map<String, SpeakerRoute> routesByKey,
		CinemaClientConfig config, double temperatureC, double humidityPercent,
		double pressureKpa, DirectionalPlan plan, Set<String> producedRayKeys) {
		if (!lateScatteringEnabled(config) || taps == null || taps.isEmpty()) {
			return List.of();
		}
		if (rtEarlyDiffuseActive(config)) {
			return List.of();
		}
		List<ScatterContribution> contributions = new ArrayList<>();
		for (ReflectionTap tap : taps) {
			if (tap == null || tap.scatteredGain() <= 0.0) {
				continue;
			}
			SpeakerRoute route = routesByKey.get(tap.sourceKey());
			if (route == null) {
				continue;
			}
			SpeakerBlockEntity speaker = route.speaker();
			SpeakerDataProfile profile = speakerProfile(speaker);
			Vec3 reflectionPoint = new Vec3(tap.reflectionPoint().x(),
				tap.reflectionPoint().y(), tap.reflectionPoint().z());
			SpeakerDirectivityService.Angles angles =
				SpeakerDirectivityService.angles(speaker.acousticFrontPosition(),
					speaker.acousticForward(), reflectionPoint);
			AcousticMaterial scatteredMaterial = tap.scatteredMaterial();
			CommonAcousticFirProfile firProfile =
				CommonAcousticFirProfile.reflection(profile,
					angles.horizontal(), angles.vertical(),
					AcousticScale.blocksToMeters(tap.pathLength()),
					config.airAbsorption(), temperatureC, humidityPercent,
					pressureKpa, scatteredMaterial, tap.occlusion(),
					subwooferBand(speaker, profile));
			ScatterRayBudget.Budget budget =
				plan.budgets().get("1:" + route.channel());
			boolean directional = budget != null
				&& plan.pathKeys().contains(tap.key())
				&& producedRayKeys.contains(tap.key());
			double scale = directional
				? Math.sqrt(1.0 - budget.directionalShare()) : 1.0;
			double amplitude = tap.scatteredGain() * speakerGain(speaker)
				* overallGain(firProfile) * scale;
			ScatterContribution contribution = scatterContribution(
				route.channel(), amplitude,
				tap.delaySeconds() + directDelaySeconds(speaker),
				AcousticScale.blocksToMeters(tap.pathLength()),
				scatteredMaterial.high(), scatteredMaterial);
			if (contribution != null) {
				contributions.add(contribution);
			}
		}
		return List.copyOf(contributions);
	}

	/**
	 * S2a: deterministic cosine-weighted hemisphere taps for first-order
	 * scattered energy. The specular path delay is used as the arrival proxy;
	 * directions are seeded by the tap key so they do not flicker.
	 */
	private RayResult buildFirstOrderRays(
		List<ReflectionTap> taps, Map<String, SpeakerRoute> routesByKey,
		CinemaClientConfig config, double temperatureC, double humidityPercent,
		double pressureKpa, Vec3 listener, Vec3 forward,
		DirectionalPlan plan) {
		if (!lateScatteringEnabled(config) || taps == null || taps.isEmpty()) {
			return new RayResult(List.of(), Set.of());
		}
		if (rtEarlyDiffuseActive(config)) {
			return new RayResult(List.of(), Set.of());
		}
		List<LateReflectionBus.Tap> rays = new ArrayList<>();
		Set<String> produced = new HashSet<>();
		for (ReflectionTap tap : taps) {
			if (tap == null || tap.scatteredGain() <= 0.0
				|| tap.normal().lengthSqr() < 1.0e-12
				|| !plan.pathKeys().contains(tap.key())) {
				continue;
			}
			SpeakerRoute route = routesByKey.get(tap.sourceKey());
			if (route == null) {
				continue;
			}
			ScatterRayBudget.Budget budget =
				plan.budgets().get("1:" + route.channel());
			if (budget == null || budget.directionalShare() <= 0.0) {
				continue;
			}
			double rayScale = Math.sqrt(budget.directionalShare()
				/ FIRST_ORDER_RAYS_PER_PATH);
			SpeakerBlockEntity speaker = route.speaker();
			SpeakerDataProfile profile = speakerProfile(speaker);
			Vec3 reflectionPoint = new Vec3(tap.reflectionPoint().x(),
				tap.reflectionPoint().y(), tap.reflectionPoint().z());
			SpeakerDirectivityService.Angles angles =
				SpeakerDirectivityService.angles(speaker.acousticFrontPosition(),
					speaker.acousticForward(), reflectionPoint);
			AcousticMaterial scatteredMaterial = tap.scatteredMaterial();
			CommonAcousticFirProfile firProfile =
				CommonAcousticFirProfile.reflection(profile,
					angles.horizontal(), angles.vertical(),
					AcousticScale.blocksToMeters(tap.pathLength()),
					config.airAbsorption(), temperatureC, humidityPercent,
					pressureKpa, scatteredMaterial, tap.occlusion(),
					subwooferBand(speaker, profile));
			double amplitude = tap.scatteredGain() * speakerGain(speaker)
				* overallGain(firProfile) * rayScale;
			Vec3 toListener = listener.subtract(reflectionPoint);
			Point3 normal = tap.normal();
			if (normal.dot(new Point3(toListener.x, toListener.y,
				toListener.z)) < 0.0) {
				normal = normal.scale(-1.0);
			}
			List<Point3> directions = DiffuseRaySampler.directions(normal,
				tap.key(), FIRST_ORDER_RAYS_PER_PATH);
			MaterialReflectionFilter filter = config.lateMaterialEq()
				? MaterialReflectionFilter.of(scatteredMaterial,
					CinemaAudioEngine.SAMPLE_RATE)
				: MaterialReflectionFilter.FLAT;
			double cutoff = Math.max(2_000.0,
				12_000.0 - 6_000.0 * scatteredMaterial.high()
					- 150.0 * AcousticScale.blocksToMeters(tap.pathLength()));
			boolean rayAdded = false;
			for (int index = 0; index < directions.size(); index++) {
				double delay = tap.delaySeconds() + directDelaySeconds(speaker)
					+ index * 0.003;
				if (delay >= lateBusMaxDelaySeconds
					|| delay >= CinemaAudioEngine.lateBusMaxDelaySeconds()) {
					scatterTapsAboveDelay++;
					continue;
				}
				Point3 direction = directions.get(index);
				Vec3 world = new Vec3(direction.x(), direction.y(),
					direction.z());
				float[] worldDirection = toWorldDirection(world);
				// engineTaps() assigns the VBAP weights from the wet layout;
				// a second pan here would be discarded and can rebuild the
				// convex hull for nothing.
				rays.add(new LateReflectionBus.Tap(route.channel(), delay,
					amplitude, cutoff, worldDirection, null, null,
					"diffuse:" + tap.key() + ":" + index, filter)
					.withOrder(1));
				rayAdded = true;
			}
			if (rayAdded) {
				produced.add(tap.key());
			}
		}
		return new RayResult(List.copyOf(rays), Set.copyOf(produced));
	}

	/**
	 * Builds diffuse aggregate contributions and selected higher-order
	 * directional rays. Selected paths split their scatter energy between the
	 * aggregate and {@code HIGHER_ORDER_RAYS_PER_PATH} direction taps.
	 */
	private PathScatterResult buildPathScatter(
		List<LatePathCandidate> candidates, CinemaClientConfig config,
		double temperatureC, double humidityPercent, double pressureKpa,
		Vec3 listener, Vec3 forward, long nowMillis) {
		if (!lateScatteringEnabled(config) || candidates == null
			|| candidates.isEmpty()) {
			return new PathScatterResult(List.of(), List.of());
		}
		if (rtEarlyDiffuseActive(config)) {
			return new PathScatterResult(List.of(), List.of());
		}
		Map<String, ScatterRayBudget.Budget> budgets =
			pathRayBudgets(candidates, nowMillis);
		Set<String> rayPaths = selectRayPaths(candidates, budgets);
		List<ScatterContribution> contributions = new ArrayList<>();
		List<LateReflectionBus.Tap> rays = new ArrayList<>();
		for (LatePathCandidate candidate : candidates) {
			accumulatePathScatter(candidate, budgets, rayPaths, config,
				temperatureC, humidityPercent, pressureKpa, listener, forward,
				contributions, rays);
		}
		return new PathScatterResult(List.copyOf(contributions),
			List.copyOf(rays));
	}

	/** Accumulates one candidate's diffuse contribution and optional rays. */
	private void accumulatePathScatter(LatePathCandidate candidate,
									   Map<String, ScatterRayBudget.Budget> budgets,
									   Set<String> rayPaths,
									   CinemaClientConfig config,
									   double temperatureC,
									   double humidityPercent,
									   double pressureKpa,
									   Vec3 listener, Vec3 forward,
									   List<ScatterContribution> contributions,
									   List<LateReflectionBus.Tap> rays) {
		if (candidate == null || candidate.path() == null) {
			return;
		}
		ScatterContribution contribution = buildPathScatter(candidate,
			config, temperatureC, humidityPercent, pressureKpa);
		if (contribution == null) {
			return;
		}
		String group = candidate.path().channel() + ":"
			+ candidate.path().order();
		ScatterRayBudget.Budget budget = budgets.get(group);
		boolean selected = rayPaths.contains(
			candidate.path().sourcePathKey());
		List<LateReflectionBus.Tap> candidateRays = selected
			&& budget != null
			? buildPathRayTaps(candidate, Math.sqrt(contribution.energy()),
				config, listener, forward, budget.directionalShare())
			: List.of();
		if (!candidateRays.isEmpty() && budget != null) {
			contributions.add(new ScatterContribution(contribution.channel(),
				contribution.energy() * (1.0 - budget.directionalShare()),
				contribution.delaySeconds(), contribution.dampingHz(),
				contribution.material()));
			rays.addAll(candidateRays);
		} else {
			contributions.add(contribution);
		}
	}

	private Map<String, ScatterRayBudget.Budget> pathRayBudgets(
		List<LatePathCandidate> candidates, long nowMillis) {
		Map<String, double[]> energies = new HashMap<>();
		for (LatePathCandidate candidate : candidates) {
			if (candidate == null || candidate.path() == null
				|| candidate.path().scatteredGain() <= 0.0) {
				continue;
			}
			String group = candidate.path().channel() + ":"
				+ candidate.path().order();
			double[] sums = energies.computeIfAbsent(group,
				ignored -> new double[2]);
			sums[0] += candidate.path().gain() * candidate.path().gain();
			sums[1] += candidate.path().scatteredGain()
				* candidate.path().scatteredGain();
		}
		Map<String, ScatterRayBudget.Budget> budgets = new HashMap<>();
		for (Map.Entry<String, double[]> entry : energies.entrySet()) {
			double[] sums = entry.getValue();
			budgets.put(entry.getKey(), scatterRayBudget.update(
				entry.getKey(), sums[0], sums[1],
				MAX_ORDER_RAY_PATHS_PER_CHANNEL_ORDER, nowMillis));
		}
		return budgets;
	}

	/** Selects the dynamic number of strongest paths per channel/order. */
	private static Set<String> selectRayPaths(
		List<LatePathCandidate> candidates,
		Map<String, ScatterRayBudget.Budget> budgets) {
		Map<String, List<LatePathCandidate>> groups = new HashMap<>();
		for (LatePathCandidate candidate : candidates) {
			if (candidate == null || candidate.path() == null
				|| candidate.path().scatteredGain() <= 0.0) {
				continue;
			}
			String group = candidate.path().channel() + ":"
				+ candidate.path().order();
			groups.computeIfAbsent(group, key -> new ArrayList<>())
				.add(candidate);
		}
		Set<String> selected = new HashSet<>();
		for (Map.Entry<String, List<LatePathCandidate>> entry
			: groups.entrySet()) {
			ScatterRayBudget.Budget budget = budgets.get(entry.getKey());
			if (budget == null || budget.rayPaths() <= 0) {
				continue;
			}
			List<LatePathCandidate> group = entry.getValue();
			group.sort(Comparator.comparingDouble(
				(LatePathCandidate candidate) ->
					candidate.path().scatteredGain()).reversed());
			int count = Math.min(budget.rayPaths(), group.size());
			for (int i = 0; i < count; i++) {
				selected.add(group.get(i).path().sourcePathKey());
			}
		}
		return selected;
	}

	private List<LateReflectionBus.Tap> buildPathRayTaps(
		LatePathCandidate candidate, double amplitude,
		CinemaClientConfig config, Vec3 listener, Vec3 forward,
		double directionalShare) {
		ReflectionPathTap path = candidate.path();
		SpeakerBlockEntity speaker = candidate.speaker();
		if (path == null || speaker == null || amplitude <= 0.0
			|| path.lastNormal().lengthSqr() < 1.0e-12
			|| path.reflectionPoints().isEmpty()) {
			return List.of();
		}
		Point3 last = path.reflectionPoints()
			.get(path.reflectionPoints().size() - 1);
		Vec3 lastPoint = new Vec3(last.x(), last.y(), last.z());
		Vec3 toListener = listener.subtract(lastPoint);
		Point3 normal = path.lastNormal();
		if (normal.dot(new Point3(toListener.x, toListener.y, toListener.z))
			< 0.0) {
			normal = normal.scale(-1.0);
		}
		List<Point3> directions = DiffuseRaySampler.directions(normal,
			path.sourcePathKey(), HIGHER_ORDER_RAYS_PER_PATH);
		AcousticMaterial scatteredMaterial = path.scatteredMaterial();
		MaterialReflectionFilter filter = config.lateMaterialEq()
			? MaterialReflectionFilter.of(scatteredMaterial,
				CinemaAudioEngine.SAMPLE_RATE)
			: MaterialReflectionFilter.FLAT;
		double cutoff = Math.max(2_000.0,
			12_000.0 - 6_000.0 * scatteredMaterial.high()
				- 150.0 * AcousticScale.blocksToMeters(path.pathLength()));
		double rayScale = Math.sqrt(Math.max(0.0, directionalShare)
			/ HIGHER_ORDER_RAYS_PER_PATH);
		List<LateReflectionBus.Tap> rays = new ArrayList<>();
		for (int index = 0; index < directions.size(); index++) {
			double delay = path.delaySeconds() + directDelaySeconds(speaker)
				+ index * 0.002;
			if (delay >= lateBusMaxDelaySeconds
				|| delay >= CinemaAudioEngine.lateBusMaxDelaySeconds()) {
				scatterTapsAboveDelay++;
				continue;
			}
			Point3 direction = directions.get(index);
			Vec3 world = new Vec3(direction.x(), direction.y(), direction.z());
			float[] worldDirection = toWorldDirection(world);
			// Pan weights come from engineTaps() only.
			rays.add(new LateReflectionBus.Tap(path.channel(), delay,
				amplitude * rayScale, cutoff, worldDirection,
				null, null,
				"diffuse:" + path.sourcePathKey() + ":" + index, filter)
				.withOrder(path.order()));
		}
		return List.copyOf(rays);
	}

	private ScatterContribution buildPathScatter(LatePathCandidate candidate,
												 CinemaClientConfig config,
												 double temperatureC,
												 double humidityPercent,
												 double pressureKpa) {
		if (candidate == null) {
			return null;
		}
		ReflectionPathTap path = candidate.path();
		SpeakerBlockEntity speaker = candidate.speaker();
		if (path == null || speaker == null || path.scatteredGain() <= 0.0
			|| path.reflectionPoints().isEmpty() || path.materials().isEmpty()) {
			return null;
		}
		SpeakerDataProfile profile = speakerProfile(speaker);
		Point3 first = path.reflectionPoints().get(0);
		Vec3 reflectionPoint = new Vec3(first.x(), first.y(), first.z());
		SpeakerDirectivityService.Angles angles =
			SpeakerDirectivityService.angles(speaker.acousticFrontPosition(),
				speaker.acousticForward(), reflectionPoint);
		AcousticMaterial scatteredMaterial = path.scatteredMaterial();
		CommonAcousticFirProfile firProfile =
			CommonAcousticFirProfile.reflection(profile,
				angles.horizontal(), angles.vertical(),
				AcousticScale.blocksToMeters(path.pathLength()),
				config.airAbsorption(), temperatureC, humidityPercent,
				pressureKpa, scatteredMaterial, path.occlusion(),
				subwooferBand(speaker, profile));
		double amplitude = path.scatteredGain() * speakerGain(speaker)
			* overallGain(firProfile);
		return scatterContribution(path.channel(), amplitude,
			path.delaySeconds() + directDelaySeconds(speaker),
			AcousticScale.blocksToMeters(path.pathLength()),
			scatteredMaterial.high(), scatteredMaterial);
	}

	private ScatterContribution scatterContribution(int channel,
													double amplitude,
													double delay,
													double distanceMeters,
													double meanHigh,
													AcousticMaterial material) {
		if (!(amplitude > 0.0) || !Double.isFinite(delay)) {
			return null;
		}
		if (delay >= lateBusMaxDelaySeconds
			|| delay >= CinemaAudioEngine.lateBusMaxDelaySeconds()) {
			scatterTapsAboveDelay++;
			return null;
		}
		double cutoff = Math.max(2_000.0,
			12_000.0 - 6_000.0 * meanHigh - 150.0 * distanceMeters);
		return new ScatterContribution(channel, amplitude * amplitude, delay,
			cutoff, material);
	}

	/**
	 * Rebuilds the six-channel diffuse send from first- and second-order
	 * contributions. Called after any tier changes.
	 */
	private void rebuildScatterTaps(boolean materialEq) {
		ScatterAccumulator accumulator = new ScatterAccumulator();
		addScatter(accumulator, firstOrderScatter);
		addScatter(accumulator, order2Scatter);
		List<LateReflectionBus.Tap> aggregate = accumulator.build(
			physicalSpeakerPositions, physicalSpeakerChannels, "scatter:",
			materialEq, CinemaAudioEngine.SAMPLE_RATE);
		double rayEnergy = 0.0;
		int rayCount = diffuseRayTaps.size() + order2RayTaps.size();
		List<LateReflectionBus.Tap> merged = new ArrayList<>(
			aggregate.size() + rayCount);
		merged.addAll(aggregate);
		rayEnergy += addRays(merged, diffuseRayTaps);
		rayEnergy += addRays(merged, order2RayTaps);
		scatterEnergy = accumulator.totalEnergy() + rayEnergy;
		scatterTaps = List.copyOf(merged);
	}

	private static double addRays(List<LateReflectionBus.Tap> target,
								  List<LateReflectionBus.Tap> rays) {
		double energy = 0.0;
		for (LateReflectionBus.Tap ray : rays) {
			target.add(ray);
			energy += ray.gain() * ray.gain();
		}
		return energy;
	}

	private static void addScatter(ScatterAccumulator accumulator,
								   List<ScatterContribution> contributions) {
		for (ScatterContribution contribution : contributions) {
			accumulator.add(contribution.channel(), contribution.energy(),
				contribution.delaySeconds(), contribution.dampingHz(),
				contribution.material());
		}
	}

	private boolean rtEarlyDiffuseActive(CinemaClientConfig config) {
		// Only switch off the CPU early-diffuse producers after an actual RT
		// early field has been published. Until then the CPU field is the
		// fallback, so an RT failure cannot leave an early-energy hole.
		return rtEarlyReady && RT_EARLY_DIFFUSE_ENABLED && config != null
			&& config.lateReverb() && config.rayTracingEnabled();
	}

	private static boolean lateScatteringEnabled(CinemaClientConfig config) {
		return config != null && config.lateReverb()
			&& config.scatteringEnabled();
	}

	/**
	 * Converts one order-1/2 RT next-event hit into an early-bus tap. The
	 * speaker index is the physical speaker that received the NEE ray, so the
	 * tap keeps its exact path delay and directivity instead of the 5.1 channel
	 * centroid.
	 */
	private LateReflectionBus.Tap rtEarlyTap(CudaRayTracer.Hit hit,
											 int channel, int speakerIndex,
											 double tapDelay,
											 double pathMeters,
											 double gain,
											 CinemaClientConfig config) {
		AcousticMaterial material = materialFor(hit.material());
		Vec3 reflectionPoint = new Vec3(hit.hitX(), hit.hitY(), hit.hitZ());
		double directivity = rtSpeakerDirectivity(speakerIndex,
			reflectionPoint, pathMeters, material, config);
		double damping = Math.max(2_000.0,
			12_000.0 - 150.0 * pathMeters);
		MaterialReflectionFilter filter = config != null
			&& config.lateMaterialEq() && material != null
			? MaterialReflectionFilter.of(material,
				CinemaAudioEngine.SAMPLE_RATE)
			: MaterialReflectionFilter.FLAT;
		String key = "rtearly:" + hit.order() + ":" + channel + ":"
			+ speakerIndex + ":" + Math.round(tapDelay * 1_000.0) + ":"
			+ Math.round(hit.hitX() * 4.0) + ":"
			+ Math.round(hit.hitY() * 4.0) + ":"
			+ Math.round(hit.hitZ() * 4.0);
		return new LateReflectionBus.Tap(channel, tapDelay,
			gain * directivity, damping,
			new float[]{hit.dirX(), hit.dirY(), hit.dirZ()},
			speakerIndex >= 0 ? new int[]{speakerIndex} : null,
			speakerIndex >= 0 ? new float[]{1.0f} : null,
			key, filter, hit.order(), hit.bands());
	}

	/**
	 * Physical-speaker directivity at one reflection point. Unknown speaker
	 * slots degrade to unity so RT remains usable without a speaker profile.
	 */
	private double rtSpeakerDirectivity(int speakerIndex,
										Vec3 reflectionPoint,
										double pathMeters,
										AcousticMaterial material,
										CinemaClientConfig config) {
		if (speakerIndex < 0 || reflectionPoint == null || config == null
			|| physicalSpeakerProfiles == null
			|| speakerIndex >= physicalSpeakerProfiles.length
			|| physicalSpeakerProfiles[speakerIndex] == null
			|| physicalSpeakerFronts == null
			|| speakerIndex >= physicalSpeakerFronts.length
			|| physicalSpeakerForwards == null
			|| speakerIndex >= physicalSpeakerForwards.length) {
			return 1.0;
		}
		SubwooferBand subwoofer = physicalSpeakerSubwoofers != null
			&& speakerIndex < physicalSpeakerSubwoofers.length
			? physicalSpeakerSubwoofers[speakerIndex] : null;
		return speakerDirectivityGain(physicalSpeakerProfiles[speakerIndex],
			physicalSpeakerFronts[speakerIndex],
			physicalSpeakerForwards[speakerIndex], reflectionPoint, pathMeters,
			material, config.airAbsorption(), config.airTemperatureC(),
			config.airHumidityPercent(), AirAbsorption.REFERENCE_PRESSURE_KPA,
			subwoofer);
	}

	/**
	 * Profile-based directivity gain shared by RT and GPU specular taps. The
	 * explicit air parameters keep this testable without a live config.
	 */
	static double speakerDirectivityGain(SpeakerDataProfile profile,
										 Vec3 front, Vec3 forward,
										 Vec3 reflectionPoint,
										 double pathMeters,
										 AcousticMaterial material,
										 boolean airAbsorption,
										 double temperatureC,
										 double humidityPercent,
										 double pressureKpa,
										 SubwooferBand subwoofer) {
		if (profile == null || front == null || forward == null
			|| reflectionPoint == null) {
			return 1.0;
		}
		SpeakerDirectivityService.Angles angles =
			SpeakerDirectivityService.angles(front, forward, reflectionPoint);
		CommonAcousticFirProfile fir = CommonAcousticFirProfile.reflection(
			profile, angles.horizontal(), angles.vertical(), pathMeters,
			airAbsorption, temperatureC, humidityPercent, pressureKpa,
			material, OcclusionResult.NONE, subwoofer);
		return overallGain(fir);
	}

	/**
	 * Builds one single-edge diffraction tap per physical speaker whose direct
	 * segment is blocked. The solver is opt-in via
	 * {@code -Dcinema.audio.diffraction=true}; the level trim is
	 * {@code -Dcinema.audio.diffractionGainDb}. These taps use their own
	 * {@code diff:} keys and never enter the diffuse late bins.
	 */
	private List<LateReflectionBus.Tap> buildDiffractionTaps(
		Vec3 listener, CinemaClientConfig config) {
		if (config == null || !config.diffractionEnabled()
			|| rtGrid == null || listener == null
			|| physicalSpeakerWorldPositions == null
			|| physicalSpeakerWorldPositions.length == 0) {
			return List.of();
		}
		double metersPerBlock = Math.max(1.0e-6,
			AcousticScale.blocksToMeters(1.0));
		double speed = DirectPropagationDelay.SPEED_OF_SOUND;
		double maxDelay = Math.min(lateBusMaxDelaySeconds,
			CinemaAudioEngine.lateBusMaxDelaySeconds());
		double level = Math.pow(10.0, config.diffractionGainDb() / 20.0);
		List<LateReflectionBus.Tap> taps = new ArrayList<>();
		for (int speaker = 0; speaker < physicalSpeakerWorldPositions.length;
			 speaker++) {
			float[] source = physicalSpeakerWorldPositions[speaker];
			if (source == null) {
				continue;
			}
			EdgeDiffractionSolver.Path path = EdgeDiffractionSolver.solve(
				rtGrid, source[0], source[1], source[2], listener.x,
				listener.y, listener.z, metersPerBlock, speed);
			if (path == null) {
				continue;
			}
			int channel = physicalSpeakerChannels != null
				&& speaker < physicalSpeakerChannels.length
				? physicalSpeakerChannels[speaker] : speaker;
			if (channel < 0 || channel >= LateReflectionBus.CHANNELS) {
				continue;
			}
			double directMeters = AcousticScale.blocksToMeters(
				Math.sqrt((source[0] - listener.x)
					* (source[0] - listener.x)
					+ (source[1] - listener.y)
					* (source[1] - listener.y)
					+ (source[2] - listener.z)
					* (source[2] - listener.z)));
			double directDelay = physicalSpeakerDirectDelays != null
				&& speaker < physicalSpeakerDirectDelays.length
				? physicalSpeakerDirectDelays[speaker] : 0.0;
			double tapDelay = (path.pathMeters() - directMeters) / speed
				+ directDelay;
			if (!(tapDelay >= 0.0) || tapDelay >= maxDelay) {
				continue;
			}
			double gain = Math.pow(10.0, path.attenuationDb() / 20.0)
				/ Math.max(1.0, path.pathMeters()) * level;
			if (speaker < physicalSpeakerGains.length) {
				gain *= physicalSpeakerGains[speaker];
			}
			gain *= rtSpeakerDirectivity(speaker,
				new Vec3(path.edgeX(), path.edgeY(), path.edgeZ()),
				path.pathMeters(), null, config);
			String key = "diff:" + speaker + ":" + channel + ":"
				+ Math.round(path.edgeX() * 4.0) + ":"
				+ Math.round(path.edgeY() * 4.0) + ":"
				+ Math.round(path.edgeZ() * 4.0);
			taps.add(new LateReflectionBus.Tap(channel, tapDelay, gain,
				4_000.0, new float[]{path.dirX(), path.dirY(), path.dirZ()},
				null, null, key, MaterialReflectionFilter.FLAT, 1));
			if (taps.size() >= DIFFRACTION_MAX_TAPS) {
				break;
			}
		}
		return List.copyOf(taps);
	}

	private LateReflectionBus.Tap lateTapFromPath(ReflectionPathTap path,
												 SpeakerBlockEntity speaker,
												 CinemaClientConfig config,
												 double temperatureC,
												 double humidityPercent,
												 double pressureKpa,
												 Vec3 listener,
												 Vec3 forward) {
		if (path == null || path.reflectionPoints().isEmpty()
			|| path.materials().isEmpty()) {
			return null;
		}
		Point3 firstPoint = path.reflectionPoints().get(0);
		Vec3 firstReflection = new Vec3(firstPoint.x(), firstPoint.y(),
			firstPoint.z());
		SpeakerDirectivityService.Angles angles =
			SpeakerDirectivityService.angles(speaker.acousticFrontPosition(),
				speaker.acousticForward(), firstReflection);
		SpeakerDataProfile profile = speakerProfile(speaker);
		AcousticMaterial firMaterial =
			lateScatteringEnabled(config) || config.lateMaterialEq()
				? path.specularMaterial() : path.materials().get(0);
		CommonAcousticFirProfile firProfile =
			CommonAcousticFirProfile.reflection(profile,
				angles.horizontal(), angles.vertical(),
				AcousticScale.blocksToMeters(path.pathLength()),
				config.airAbsorption(), temperatureC, humidityPercent,
				pressureKpa, firMaterial, path.occlusion(),
				subwooferBand(speaker, profile));
		// fromPath() already applies path.gain(); pass only the speaker/FIR
		// level so the total is path.gain * speakerGain * overallGain.
		double gain = speakerGain(speaker) * overallGain(firProfile);
		double tapGain = path.gain() * gain;
		double delay = path.delaySeconds() + directDelaySeconds(speaker);
		if (delay >= lateBusMaxDelaySeconds
			|| delay >= CinemaAudioEngine.lateBusMaxDelaySeconds()) {
			lateTapsAboveDelay++;
			return null;
		}
		Point3 lastPoint = path.reflectionPoints()
			.get(path.reflectionPoints().size() - 1);
		// VBAP needs the direction from the listener to the virtual source.
		// The propagation direction (last reflection point -> listener) is the
		// negative of this vector and would mirror left/right and front/back.
		// Taps store the world-space direction so a head turn never has to
		// rewrite them; only the pan weights need the listener frame.
		Vec3 arrival = new Vec3(lastPoint.x() - listener.x,
			lastPoint.y() - listener.y, lastPoint.z() - listener.z);
		float[] direction = toWorldDirection(arrival);
		// engineTaps() is the single place that assigns VBAP output weights.
		LateReflectionBus.Tap tap = LateReflectionBus.Tap.fromPath(path, gain,
			direction, null, null,
			config.lateMaterialEq(), CinemaAudioEngine.SAMPLE_RATE);
		if (delay == path.delaySeconds()) {
			return tap;
		}
		return new LateReflectionBus.Tap(tap.channel(), delay, tap.gain(),
			tap.dampingHz(), tap.direction(), tap.outputChannels(),
			tap.outputWeights(), tap.key(), tap.materialFilter(),
			tap.order(), tap.bands());
	}

	private static List<ReflectionTap> selectFirstOrderTaps(
		List<ReflectionTap> taps, Set<String> previousKeys) {
		Map<String, List<ReflectionTap>> bySource = new LinkedHashMap<>();
		for (ReflectionTap tap : taps) {
			bySource.computeIfAbsent(tap.sourceKey(), key -> new ArrayList<>())
				.add(tap);
		}
		List<ReflectionTap> selected = new ArrayList<>();
		Set<String> chosen = new HashSet<>();
		for (List<ReflectionTap> group : bySource.values()) {
			for (ReflectionTap tap : ImageSourceSolver.strongest(group,
				FIRST_ORDER_REFLECTIONS_PER_SPEAKER, previousKeys)) {
				if (selected.size() >= MAX_FIRST_ORDER_REFLECTIONS) {
					return selected;
				}
				if (chosen.add(tap.key())) {
					selected.add(tap);
				}
			}
		}
		for (ReflectionTap tap : ImageSourceSolver.strongest(taps,
			MAX_FIRST_ORDER_REFLECTIONS, previousKeys)) {
			if (selected.size() >= MAX_FIRST_ORDER_REFLECTIONS) {
				break;
			}
			if (chosen.add(tap.key())) {
				selected.add(tap);
			}
		}
		return selected;
	}

	private List<LatePathCandidate> selectPremium(
		List<LatePathCandidate> candidates, int order, int max,
		double lateMaxDelaySeconds) {
		double limit = Math.min(MAX_PREMIUM_DELAY_SECONDS, lateMaxDelaySeconds);
		List<LatePathCandidate> selected = new ArrayList<>();
		for (LatePathCandidate candidate : candidates) {
			if (candidate.path().order() == order
				&& candidateDelaySeconds(candidate) <= limit) {
				selected.add(candidate);
			}
		}
		selected.sort((first, second) -> Double.compare(
			second.path().gain(), first.path().gain()));
		if (selected.size() > max) {
			selected = new ArrayList<>(selected.subList(0, max));
		}
		return List.copyOf(selected);
	}

	/**
	 * Extra direct flight time of one speaker, relative to the nearest selected
	 * speaker. Late paths add the same offset so direct and reflected sound
	 * from the same speaker keep their physical relative timing.
	 */
	private double directDelaySeconds(SpeakerBlockEntity speaker) {
		Double delay = directDelayBySource.get(sourceKey(speaker));
		return delay == null ? 0.0 : delay;
	}

	private double candidateDelaySeconds(LatePathCandidate candidate) {
		return candidate.path().delaySeconds()
			+ directDelaySeconds(candidate.speaker());
	}

	private static Set<String> pathKeys(List<LatePathCandidate> candidates) {
		Set<String> keys = new HashSet<>();
		for (LatePathCandidate candidate : candidates) {
			keys.add(candidate.path().pathKey());
		}
		return keys;
	}

	private List<LateReflectionBus.Tap> busTaps(
		List<LatePathCandidate> candidates, Set<String> excluded,
		CinemaClientConfig config, double temperatureC, double humidityPercent,
		double pressureKpa, Vec3 listener, Vec3 forward,
		ReflectionDelayLimit delayLimit) {
		List<LateReflectionBus.Tap> taps = new ArrayList<>();
		for (LatePathCandidate candidate : candidates) {
			if (excluded.contains(candidate.path().pathKey())) {
				continue;
			}
			if (candidateDelaySeconds(candidate)
				> delayLimit.maxDelaySeconds(candidate.path().order())) {
				lateTapsAboveDelay++;
				continue;
			}
			LateReflectionBus.Tap tap = lateTapFromPath(candidate.path(),
				candidate.speaker(), config, temperatureC, humidityPercent,
				pressureKpa, listener, forward);
			if (tap != null) {
				taps.add(tap);
			}
		}
		return taps;
	}

	private List<ReflectionSource> buildPremiumSources(
		List<LatePathCandidate> candidates, Vec3 listener, Vec3 forward,
		CinemaClientConfig config, double temperatureC, double humidityPercent,
		double pressureKpa) {
		if (candidates.isEmpty()) {
			premiumReflectionFilters.clear();
			return List.of();
		}
		List<ReflectionSource> sources = new ArrayList<>(candidates.size());
		Set<String> keys = new HashSet<>();
		for (LatePathCandidate candidate : candidates) {
			ReflectionSource source = premiumSource(candidate, listener, forward,
				config, temperatureC, humidityPercent, pressureKpa);
			if (source != null) {
				sources.add(source);
				keys.add(source.key());
			}
		}
		premiumReflectionFilters.keySet().retainAll(keys);
		return List.copyOf(sources);
	}

	private ReflectionSource premiumSource(LatePathCandidate candidate,
										   Vec3 listener, Vec3 forward,
										   CinemaClientConfig config,
										   double temperatureC,
										   double humidityPercent,
										   double pressureKpa) {
		ReflectionPathTap path = candidate.path();
		SpeakerBlockEntity speaker = candidate.speaker();
		if (path.reflectionPoints().isEmpty() || path.materials().isEmpty()) {
			return null;
		}
		Vec3 imageRelative = new Vec3(
			path.imageSource().x() - listener.x,
			path.imageSource().y() - listener.y,
			path.imageSource().z() - listener.z);
		float[] position = toListenerSpace(imageRelative, forward);
		Point3 firstPoint = path.reflectionPoints().get(0);
		Vec3 firstReflection = new Vec3(firstPoint.x(), firstPoint.y(),
			firstPoint.z());
		SpeakerDirectivityService.Angles angles =
			SpeakerDirectivityService.angles(speaker.acousticFrontPosition(),
				speaker.acousticForward(), firstReflection);
		SpeakerDataProfile profile = speakerProfile(speaker);
		AcousticMaterial firMaterial =
			lateScatteringEnabled(config) || config.lateMaterialEq()
				? path.specularMaterial() : path.materials().get(0);
		CommonAcousticFirProfile firProfile =
			CommonAcousticFirProfile.reflection(profile,
				angles.horizontal(), angles.vertical(),
				AcousticScale.blocksToMeters(path.pathLength()),
				config.airAbsorption(), temperatureC, humidityPercent,
				pressureKpa, firMaterial, path.occlusion(),
				subwooferBand(speaker, profile));
		String key = path.pathKey();
		MinimumPhaseFir filter = premiumReflectionFilters.get(key);
		MinimumPhaseFir design = CommonAcousticFirService.get(firProfile);
		if (design != null) {
			filter = design;
			premiumReflectionFilters.put(key, design);
		}
		if (filter == null) {
			filter = MinimumPhaseFir.FLAT;
		}
		double gain = path.gain() * speakerGain(speaker)
			* overallGain(firProfile);
		return new ReflectionSource(key, path.channel(), position[0],
			position[1], position[2], (float) gain,
			path.delaySeconds() + directDelaySeconds(speaker), filter);
	}

	/**
	 * Resets the late-path build when the listener moved or the room / config
	 * changed. The exact order-2 and the ray-traced order >= 3 stages are then
	 * advanced together by {@link #stepLatePhase}.
	 *
	 * <p>This is deliberately not a background thread: the path solver reads the
	 * live client level ({@code wallAt}, occlusion scans), which is not safe
	 * off-thread.
	 */
	private void updateLatePathBus(Vec3 listener,
								   CinemaClientConfig config,
								   List<LateReflectionBus.Tap> order2Taps,
								   long roomVersion,
								   ReflectionDelayLimit lateDelayLimit) {
		if (audio == null) {
			return;
		}
		if (!config.lateReverb()) {
			resetLatePathBuild();
			latePathResetPending = false;
			scatterTaps = List.of();
			currentLateTaps = List.of();
			rtTailProfile = null;
			gpuSpecularLateTaps = List.of();
			diffractionTaps = List.of();
			rtEarlyTaps = List.of();
			rtEarlyReady = false;
			publishReflections();
			engineTaps(currentLateTaps);
			return;
		}
		long now = System.currentTimeMillis();
		updateLatePathMovement(listener, now);
		boolean roomChanged = roomVersion != latePathRequestRoomVersion;
		boolean moved = latePathResetPending
			|| lastLatePathListener == null
			|| listener.distanceToSqr(lastLatePathListener)
				> thresholdSqrBlocks(config.latePathMoveThresholdMeters())
			|| roomChanged;
		// Even when the threshold is smaller than one tick of walking, do not
		// rebuild the bus more often than this. The old taps keep playing until
		// the replacement is published and crossfaded.
		long minResetMillis = Math.max(200L, config.reflectionUpdateMillis());
		boolean canReset = roomChanged || lastLatePathResetMillis == 0L
			|| now - lastLatePathResetMillis >= minResetMillis;
		if (moved && canReset) {
			latePathResetPending = false;
			lastLatePathListener = listener;
			lastLatePathMoveMillis = now;
			lastLatePathResetMillis = now;
			latePathRequestRoomVersion = roomVersion;
			latePathDelayLimit = lateDelayLimit;
			resetLatePathBuild();
			// Keep the previously published taps playing while the incremental
			// build catches up; only a genuinely empty set publishes nothing.
			if (!order2Taps.isEmpty() || currentLateTaps.isEmpty()) {
				currentLateTaps = withScatter(order2Taps);
				rtTailProfile = null;
				gpuSpecularLateTaps = List.of();
				diffractionTaps = List.of();
				rtEarlyTaps = List.of();
				rtEarlyReady = false;
				publishReflections();
				engineTaps(currentLateTaps);
			}
		} else if (moved) {
			latePathResetPending = true;
		}
		// The order-2 and ray-traced stages are advanced in small per-tick
		// slices by stepLatePhase().
	}

	private void updateLatePathMovement(Vec3 listener, long now) {
		if (lastLatePathSample == null) {
			lastLatePathSample = listener;
			lastLatePathSampleMillis = now;
			return;
		}
		long dt = now - lastLatePathSampleMillis;
		if (dt > 0) {
			double speed = listener.distanceTo(lastLatePathSample)
				/ (dt / 1_000.0);
			latePathMoveEma += (speed - latePathMoveEma) * 0.35;
			if (speed > 0.03) {
				lastLatePathMoveMillis = now;
			}
		}
		lastLatePathSample = listener;
		lastLatePathSampleMillis = now;
	}

	private long requiredStableMillis(CinemaClientConfig config) {
		long min = config.latePathMinStableMillis();
		long max = Math.max(min, config.latePathMaxStableMillis());
		double value = min + LATE_PATH_STABLE_MS_PER_SPEED * latePathMoveEma;
		return (long) Math.max(min, Math.min(max, value));
	}

	/**
	 * Single late-bus driver. Each call advances the pipeline one slice:
	 * exact order-2 mirrors (incremental session + sliced publish) first, then
	 * the CUDA ray-traced order >= 3 tail. {@link #publishedOrder} records how
	 * far the current build got (2 = mirrors, 3 = RT tail).
	 */
	private void stepLatePhase(ClientLevel level, Vec3 listener, Vec3 forward,
							   CinemaClientConfig config) {
		if (audio == null || !config.lateReverb()
			|| publishedOrder >= PUBLISHED_ORDER_RT) {
			return;
		}
		debugListener = listener;
		debugForward = forward;
		debugLevel = level;
		long now = System.currentTimeMillis();
		if (publishedOrder < PUBLISHED_ORDER_MIRROR) {
			stepOrder2Phase(level, listener, forward, config, now);
		} else {
			stepRtPhase(level, listener, forward, config);
		}
	}

	/** Advances the exact order-2 mirror build by one solver slice. */
	private void stepOrder2Phase(ClientLevel level, Vec3 listener, Vec3 forward,
								 CinemaClientConfig config, long now) {
		if (order2Publish != null) {
			// Finish an in-flight publish even while the listener keeps moving;
			// the work is already sliced, and abandoning it would only restart
			// the whole build later.
			finishOrder2Phase(listener, forward, config, now);
			return;
		}
		if (latePathSession == null) {
			if (now - lastLatePathMoveMillis < requiredStableMillis(config)) {
				return;
			}
			LatePathRequest request = nextOrder2Request();
			if (request == null) {
				finishOrder2Phase(listener, forward, config, now);
				return;
			}
			if (!latePathBuildActive) {
				latePathBuildActive = true;
				latePathCandidates.clear();
				latePathBuildStartMillis = now;
				latePathBuildNanos = 0L;
				latePathDelayRejected = 0;
			}
			latePathRequest = request;
			latePathSession = new ImageSourcePathSolver.Session(
				request.planes(), request.channel(), sourceKey(request.speaker()),
				pointOf(request.source()), pointOf(listener),
				ReflectionProbe.of(level), LATE_PATH_FAST_ORDER,
				MAX_FAST_REFLECTION_PATHS, 2,
				ImageSourcePathSolver.MAX_VISITS, latePathDelayLimit,
				lateScatteringEnabled(config));
		}
		long stepStart = System.nanoTime();
		boolean done = latePathSession.step(
			config.latePathStepBudgetMillis() * 1_000_000L);
		latePathBuildNanos += System.nanoTime() - stepStart;
		if (!done) {
			return;
		}
		ImageSourcePathSolver.SolveStats stats = latePathSession.stats();
		latePathDelayRejected += stats.delayRejected();
		LatePathRequest request = latePathRequest;
		for (ReflectionPathTap path : stats.paths()) {
			latePathCandidates.add(new LatePathCandidate(path,
				request.speaker()));
		}
		latePathSession = null;
		latePathRequest = null;
		if (latePathNextSource >= latePathRequests.length) {
			finishOrder2Phase(listener, forward, config, now);
		}
	}

	private LatePathRequest nextOrder2Request() {
		while (latePathNextSource < latePathRequests.length) {
			LatePathRequest request = latePathRequests[latePathNextSource++];
			if (request != null && !request.speaker().isRemoved()) {
				return request;
			}
		}
		return null;
	}

	private void finishOrder2Phase(Vec3 listener, Vec3 forward,
								   CinemaClientConfig config, long now) {
		if (!latePathBuildActive && latePathCandidates.isEmpty()
			&& order2Publish == null) {
			// lateReverb can be toggled on between reflection updates. Until the
			// next update publishes latePathRequests there is nothing to solve;
			// finishing here would publish an empty "steady" state and compute
			// upgrade against the zero epoch sentinel.
			return;
		}
		if (order2Publish == null) {
			order2Publish = new Order2Publish(listener, forward, config, now,
				new ArrayList<>(latePathCandidates));
		}
		Order2Publish job = order2Publish;
		long tickStart = System.nanoTime();
		long deadline = System.nanoTime() + PUBLISH_SLICE_NANOS;
		while (true) {
			if (job.stage == 0) {
				if (!stepOrder2Taps(job, config, deadline)) {
					job.workNanos += System.nanoTime() - tickStart;
					return;
				}
				continue;
			}
			if (job.stage == 1) {
				if (!stepOrder2Scatter(job, config, deadline)) {
					job.workNanos += System.nanoTime() - tickStart;
					return;
				}
				continue;
			}
			break;
		}
		job.workNanos += System.nanoTime() - tickStart;
		order2Publish = null;
		applyOrder2Publish(job, config);
	}

	/**
	 * Publishes the exact order-2 late set in small slices. Building every tap
	 * and scatter ray in one tick cost tens of milliseconds and showed up as a
	 * frame spike identical to a solve spike, so the work is bounded per tick
	 * and the previous taps keep playing (30 ms crossfade) until it lands.
	 */
	private static final class Order2Publish {
		final long startNanos = System.nanoTime();
		final Vec3 listener;
		final Vec3 forward;
		final double temperatureC;
		final double humidityPercent;
		final double pressureKpa;
		final long now;
		final List<LatePathCandidate> candidates;
		List<LatePathCandidate> premium2 = List.of();
		Set<String> premium2Keys = Set.of();
		Set<String> excluded = Set.of();
		final List<LatePathCandidate> order2;
		final List<LateReflectionBus.Tap> taps = new ArrayList<>();
		boolean prepared;
		int stage;
		int index;
		long workNanos;
		Map<String, ScatterRayBudget.Budget> budgets;
		Set<String> rayPaths;
		final List<ScatterContribution> contributions = new ArrayList<>();
		final List<LateReflectionBus.Tap> rays = new ArrayList<>();
		PathScatterResult order2Result;

		Order2Publish(Vec3 listener, Vec3 forward, CinemaClientConfig config,
					  long now, List<LatePathCandidate> candidates) {
			this.listener = listener;
			this.forward = forward;
			this.temperatureC = config.airTemperatureC();
			this.humidityPercent = config.airHumidityPercent();
			this.pressureKpa = AirAbsorption.REFERENCE_PRESSURE_KPA;
			this.now = now;
			this.candidates = candidates;
			this.premium2 = List.of();
			this.premium2Keys = Set.of();
			this.excluded = Set.of();
			this.order2 = new ArrayList<>();
		}
	}

	private Order2Publish order2Publish;

	/** Builds the bus taps for one slice; returns true when the stage finished. */
	private boolean stepOrder2Taps(Order2Publish job, CinemaClientConfig config,
								   long deadline) {
		if (!job.prepared) {
			job.prepared = true;
			List<LatePathCandidate> premium2 = selectPremium(job.candidates, 2,
				MAX_PREMIUM_ORDER2_REFLECTIONS,
				latePathDelayLimit.maxDelaySeconds(2));
			job.premium2 = premium2;
			job.premium2Keys = pathKeys(premium2);
			job.excluded = new HashSet<>(job.premium2Keys);
			premiumOrder2Sources = buildPremiumSources(premium2, job.listener,
				job.forward, config, job.temperatureC, job.humidityPercent,
				job.pressureKpa);
			for (LatePathCandidate candidate : job.candidates) {
				if (candidate.path().order() == 2) {
					job.order2.add(candidate);
				}
			}
		}
		while (job.index < job.candidates.size()) {
			LatePathCandidate candidate = job.candidates.get(job.index++);
			if (job.excluded.contains(candidate.path().pathKey())) {
				continue;
			}
			if (candidateDelaySeconds(candidate)
				> latePathDelayLimit.maxDelaySeconds(candidate.path().order())) {
				lateTapsAboveDelay++;
				continue;
			}
			LateReflectionBus.Tap tap = lateTapFromPath(candidate.path(),
				candidate.speaker(), config, job.temperatureC,
				job.humidityPercent, job.pressureKpa, job.listener,
				job.forward);
			if (tap != null) {
				job.taps.add(tap);
			}
			if ((job.index & 7) == 0 && System.nanoTime() >= deadline) {
				return false;
			}
		}
		job.stage = 1;
		job.index = 0;
		return true;
	}

	/** Accumulates the order-2 scatter for the current slice. */
	private boolean stepOrder2Scatter(Order2Publish job,
									  CinemaClientConfig config, long deadline) {
		if (job.index == 0) {
			if (!lateScatteringEnabled(config) || job.order2.isEmpty()) {
				job.order2Result = new PathScatterResult(List.of(), List.of());
				job.stage = 2;
				job.index = 0;
				return true;
			}
			job.budgets = pathRayBudgets(job.order2, job.now);
			job.rayPaths = selectRayPaths(job.order2, job.budgets);
		}
		while (job.index < job.order2.size()) {
			accumulatePathScatter(job.order2.get(job.index++), job.budgets,
				job.rayPaths, config, job.temperatureC, job.humidityPercent,
				job.pressureKpa, job.listener, job.forward,
				job.contributions, job.rays);
			if ((job.index & 7) == 0 && System.nanoTime() >= deadline) {
				return false;
			}
		}
		job.order2Result = new PathScatterResult(
			List.copyOf(job.contributions), List.copyOf(job.rays));
		job.contributions.clear();
		job.rays.clear();
		job.stage = 2;
		job.index = 0;
		return true;
	}

	private void applyOrder2Publish(Order2Publish job,
									CinemaClientConfig config) {
		latePathTaps = List.copyOf(job.taps);
		order2Scatter = job.order2Result == null
			? List.of() : job.order2Result.contributions();
		order2RayTaps = job.order2Result == null
			? List.of() : job.order2Result.rays();
		rebuildScatterTaps(config.lateMaterialEq());
		tapListener = job.listener;
		tapForward = job.forward;
		currentLateTaps = withScatter(latePathTaps);
		rtTailProfile = null;
		gpuSpecularLateTaps = List.of();
		diffractionTaps = List.of();
		rtEarlyTaps = List.of();
		rtEarlyReady = false;
		publishReflections();
		engineTaps(currentLateTaps);
		latePathBuildActive = false;
		publishedOrder = PUBLISHED_ORDER_MIRROR;
		// A fresh order-2 publish is the natural retry point for the RT tail.
		rtGridFailed = false;
		int order3Paths = 0;
		for (LatePathCandidate candidate : job.candidates) {
			if (candidate.path() != null && candidate.path().order() == 3) {
				order3Paths++;
			}
		}
		CinemaLog.info(CinemaLog.RECEIVER, "{}: late bus publishedOrder=2 "
				+ "solver=mirror busTaps={} requested={} premium(order=2)={} "
				+ "paths={} (order=2 paths={}, order=3 paths={}) maxDelayMs={} dropped={} "
				+ "sinceMoveMs={} buildWallMs={} solveMs={} publishWorkMs={} "
				+ "publishWallMs={}",
			receiverPos.toShortString(), effectiveBusTaps(currentLateTaps),
			currentLateTaps.size(), job.premium2.size(),
			job.candidates.size(), job.order2.size(), order3Paths,
			String.format(java.util.Locale.ROOT, "%.1f",
				latePathDelayLimit.maxDelaySeconds(2) * 1_000.0),
			latePathDelayRejected,
			job.now - lastLatePathMoveMillis,
			latePathBuildStartMillis > 0L
				? job.now - latePathBuildStartMillis : 0L,
			latePathBuildNanos / 1.0e6,
			job.workNanos / 1.0e6,
			(System.nanoTime() - job.startNanos) / 1.0e6);
		latePathCandidates.clear();
	}

	/**
	 * In-flight order >= 3 accumulation. One kernel pass runs per tick, so a
	 * build spans several ticks while the previously published taps keep
	 * playing; the field is only replaced once every pass has been folded in.
	 */
	private static final class RtBuild {
		final Vec3 listener;
		final long roomVersion;
		final int passes;
		final int rays;
		final int bounces;
		final RtLateFieldBins bins;
		final int[] speakerIndices;
		final List<LateReflectionBus.Tap> earlyTaps = new ArrayList<>();
		final float[] edr = new float[CudaRayTracer.EDR_VALUES];
		final long startNanos = System.nanoTime();
		int pass;
		int connected;
		long gridNanos;
		long traceNanos;

		RtBuild(Vec3 listener, long roomVersion, int passes,
				int rays, int bounces, RtLateFieldBins bins,
				int[] speakerIndices) {
			this.listener = listener;
			this.roomVersion = roomVersion;
			this.passes = passes;
			this.rays = rays;
			this.bounces = bounces;
			this.bins = bins;
			this.speakerIndices = speakerIndices;
		}
	}

	/**
	 * Converts the GPU EDR grid into a per-input, per-band decay profile for
	 * the continuous diffuse tail. The time axis is kept so each band can decay
	 * at its own measured rate; a channel with no late energy is left null.
	 */
	private static LateTailProfile tailProfileFromEdr(float[] edr) {
		if (edr == null || edr.length < CudaRayTracer.EDR_VALUES) {
			return null;
		}
		return LateTailProfile.fromEdr(edr, CudaRayTracer.EDR_TIME_BINS,
			CudaRayTracer.EDR_BIN_SECONDS, RtLateFieldBins.CHANNELS,
			HighFrequencyBands.COUNT);
	}

	/** One-line diagnostic: measured per-band T30 and 20 kHz / 1 kHz tilt. */
	private static String tailSummary(LateTailProfile profile) {
		if (profile == null) {
			return "legacy";
		}
		double oneK = averageT30(profile, 2);
		double fourK = averageT30(profile, 4);
		double eightK = averageT30(profile, 5);
		double sixteenK = averageT30(profile, 6);
		double tilt = 0.0;
		int tiltCount = 0;
		for (int input = 0; input < profile.inputs(); input++) {
			float[] bands = profile.tilt(input);
			if (bands == null || bands.length < HighFrequencyBands.COUNT) {
				continue;
			}
			tilt += bands[HighFrequencyBands.COUNT - 1]
				/ Math.max(1.0e-6, bands[0]);
			tiltCount++;
		}
		if (tiltCount > 0) {
			tilt /= tiltCount;
		}
		return String.format(java.util.Locale.ROOT,
			"edr t30 1k/4k/8k/16k=%s/%s/%s/%s tilt=%s",
			t30Text(oneK), t30Text(fourK), t30Text(eightK),
			t30Text(sixteenK), t30Text(tilt));
	}

	private static String t30Text(double value) {
		return Double.isFinite(value)
			? String.format(java.util.Locale.ROOT, "%.2f", value) : "-";
	}

	/** Least-squares T30 of one EDR band, averaged over measured inputs. */
	private static double averageT30(LateTailProfile profile, int band) {
		double sum = 0.0;
		int count = 0;
		for (int input = 0; input < profile.inputs(); input++) {
			double estimate = bandT30(profile, input, band);
			if (Double.isFinite(estimate) && estimate > 0.0) {
				sum += estimate;
				count++;
			}
		}
		return count == 0 ? Double.NaN : sum / count;
	}

	private static double bandT30(LateTailProfile profile, int input,
								  int band) {
		double peak = profile.energyAt(input, band, 0.0);
		if (!(peak > 0.0)) {
			return Double.NaN;
		}
		double floor = peak * 1.0e-3;
		int bins = Math.min(profile.bins(),
			Math.max(2, (int) Math.floor(0.8 / profile.binSeconds())));
		double sx = 0.0;
		double sy = 0.0;
		double sxx = 0.0;
		double sxy = 0.0;
		int points = 0;
		for (int bin = 0; bin < bins; bin++) {
			double time = (bin + 0.5) * profile.binSeconds();
			double energy = profile.energyAt(input, band, time);
			if (energy < floor) {
				break;
			}
			double y = Math.log10(Math.max(1.0e-12, energy));
			sx += time;
			sy += y;
			sxx += time * time;
			sxy += time * y;
			points++;
		}
		if (points < 3) {
			return Double.NaN;
		}
		double denominator = points * sxx - sx * sx;
		if (Math.abs(denominator) < 1.0e-12) {
			return Double.NaN;
		}
		double slope = (points * sxy - sx * sy) / denominator;
		if (!(slope < 0.0)) {
			return Double.NaN;
		}
		// slope is log10(energy)/second; dB/s is 10x that.
		return -60.0 / (10.0 * slope);
	}

	/** Golden-ratio phase for the next pass, in {@code [0,1)}. */
	private float nextRtRayOffset() {		rtPassSerial++;
		double phase = (rtPassSerial * RT_PASS_PHASE_STEP) % 1.0;
		return (float) phase;
	}

	/** First physical speaker index per 5.1 channel, or -1. */
	private int[] rtChannelSpeakers() {
		int[] channelSpeaker = new int[RtLateFieldBins.CHANNELS];
		Arrays.fill(channelSpeaker, -1);
		for (int i = 0; i < physicalSpeakerWorldPositions.length; i++) {
			int channel = physicalSpeakerChannels != null
				&& i < physicalSpeakerChannels.length
				? physicalSpeakerChannels[i] : i;
			if (channel >= 0 && channel < channelSpeaker.length
				&& channelSpeaker[channel] < 0) {
				channelSpeaker[channel] = i;
			}
		}
		return channelSpeaker;
	}

	/** Physical indices of the speakers uploaded to the tracer, in order. */
	private int[] rtSpeakerIndices() {
		List<Integer> indices = new ArrayList<>(
			physicalSpeakerWorldPositions.length);
		for (int i = 0; i < physicalSpeakerWorldPositions.length; i++) {
			float[] position = physicalSpeakerWorldPositions[i];
			int channel = physicalSpeakerChannels != null
				&& i < physicalSpeakerChannels.length
				? physicalSpeakerChannels[i] : i;
			if (position != null && channel >= 0) {
				indices.add(i);
			}
		}
		int[] result = new int[indices.size()];
		for (int i = 0; i < result.length; i++) {
			result[i] = indices.get(i);
		}
		return result;
	}

	/**
	 * Direct-path distance and flight-time offset per 5.1 channel. World
	 * coordinates give blocks, while the acoustic equations need metres, so
	 * {@code directMeters} is converted explicitly here.
	 */
	private void rtDirectPaths(int[] channelSpeaker, Vec3 listener,
							   double[] directMeters, double[] directDelay) {
		Arrays.fill(directMeters, 0.0);
		Arrays.fill(directDelay, 0.0);
		for (int channel = 0; channel < channelSpeaker.length; channel++) {
			int speakerIndex = channelSpeaker[channel];
			if (speakerIndex < 0
				|| speakerIndex >= physicalSpeakerWorldPositions.length) {
				continue;
			}
			float[] position = physicalSpeakerWorldPositions[speakerIndex];
			if (position != null) {
				double dx = position[0] - listener.x;
				double dy = position[1] - listener.y;
				double dz = position[2] - listener.z;
				double directBlocks = Math.sqrt(dx * dx + dy * dy + dz * dz);
				directMeters[channel] =
					AcousticScale.blocksToMeters(directBlocks);
			}
			if (physicalSpeakerDirectDelays != null
				&& speakerIndex < physicalSpeakerDirectDelays.length) {
				directDelay[channel] = physicalSpeakerDirectDelays[speakerIndex];
			}
		}
	}

	/**
	 * Folds one pass into the delay/direction bins. Only order >= 3 hits that
	 * reached a speaker count: orders 1-2 are owned by the exact solver. Every
	 * speaker channel of a hit is folded, each with its own full-path delay.
	 *
	 * @return number of hits that entered the bins
	 */
	/**
	 * Mid-band scattering of one material index, or 1.0 when the index is
	 * unknown. Used only for the R4 Peak/Diffuse classification.
	 */
	private double materialScatter(int material) {
		AcousticVoxelGrid grid = rtGrid;
		if (grid == null || material < 0 || material >= grid.materials.size()) {
			return 1.0;
		}
		return grid.materials.get(material).scattering();
	}

	private int foldRtHits(RtBuild build, CudaRayTracer.Hit[] hits,
						   Vec3 listener) {
		int[] channelSpeaker = rtChannelSpeakers();
		double[] directMeters = new double[RtLateFieldBins.CHANNELS];
		double[] directDelay = new double[RtLateFieldBins.CHANNELS];
		rtDirectPaths(channelSpeaker, listener, directMeters, directDelay);
		int[] speakerIndices = build.speakerIndices;
		double[] speakerMeters = new double[speakerIndices.length];
		double[] speakerDelay = new double[speakerIndices.length];
		for (int s = 0; s < speakerIndices.length; s++) {
			int index = speakerIndices[s];
			float[] position = physicalSpeakerWorldPositions[index];
			if (position == null) {
				continue;
			}
			double dx = position[0] - listener.x;
			double dy = position[1] - listener.y;
			double dz = position[2] - listener.z;
			speakerMeters[s] = AcousticScale.blocksToMeters(
				Math.sqrt(dx * dx + dy * dy + dz * dz));
			speakerDelay[s] = physicalSpeakerDirectDelays != null
				&& index < physicalSpeakerDirectDelays.length
				? physicalSpeakerDirectDelays[index] : 0.0;
		}
		double maxDelay = Math.min(lateBusMaxDelaySeconds,
			CinemaAudioEngine.lateBusMaxDelaySeconds());
		maxDelay = Math.min(maxDelay, RtLateFieldBins.MAX_DELAY_SECONDS);
		CinemaClientConfig config = CinemaClientConfig.get();
		double speed = DirectPropagationDelay.SPEED_OF_SOUND;
		int connected = 0;
		for (CudaRayTracer.Hit hit : hits) {
			if (hit == null || hit.order() < RT_MIN_ORDER) {
				continue;
			}
			boolean added = false;
			if (hit.hasSpeakerData() && speakerIndices.length > 0) {
				double hitDx = hit.hitX() - listener.x;
				double hitDy = hit.hitY() - listener.y;
				double hitDz = hit.hitZ() - listener.z;
				double hitBlocks = Math.sqrt(hitDx * hitDx + hitDy * hitDy
					+ hitDz * hitDz);
				int speakerCount = Math.min(hit.speakerGains().length,
					speakerIndices.length);
				for (int s = 0; s < speakerCount; s++) {
					float gain = hit.speakerGain(s);
					if (!(gain > 1.0e-9f) || !Float.isFinite(gain)) {
						continue;
					}
					int physical = speakerIndices[s];
					int channel = physicalSpeakerChannels != null
						&& physical < physicalSpeakerChannels.length
						? physicalSpeakerChannels[physical] : physical;
					if (channel < 0 || channel >= RtLateFieldBins.CHANNELS) {
						continue;
					}
					double pathMeters = hit.speakerDelay(s) * speed;
					double tapDelay = (pathMeters - speakerMeters[s]) / speed
						+ speakerDelay[s];
					if (!(tapDelay >= 0.0) || tapDelay >= maxDelay) {
						continue;
					}
					if (hit.order() < RT_LATE_MIN_ORDER) {
						if (tapDelay <= RT_EARLY_MAX_DELAY_SECONDS) {
							double speakerTrim = physical
								< physicalSpeakerGains.length
								? physicalSpeakerGains[physical] : 1.0;
							build.earlyTaps.add(rtEarlyTap(hit, channel,
								physical, tapDelay, pathMeters,
								gain * speakerTrim, config));
							added = true;
						}
						continue;
					}
					if (build.bins.add(channel, tapDelay, hit.dirX(),
						hit.dirY(), hit.dirZ(), gain, hit.high(),
						hit.order(), hit.material(),
						materialScatter(hit.material()), hit.bands(),
						physical, tapDelay, hitBlocks)) {
						added = true;
					}
				}
			} else {
				for (int channel = 0; channel < RtLateFieldBins.CHANNELS;
					 channel++) {
					float gain = hit.channelGain(channel);
					if (!(gain > 1.0e-9f) || !Float.isFinite(gain)) {
						continue;
					}
					double pathMeters = hit.channelDelay(channel) * speed;
					double tapDelay = (pathMeters - directMeters[channel])
						/ speed + directDelay[channel];
					if (!(tapDelay >= 0.0) || tapDelay >= maxDelay) {
						continue;
					}
					if (hit.order() < RT_LATE_MIN_ORDER) {
						if (tapDelay <= RT_EARLY_MAX_DELAY_SECONDS) {
							int speaker = channel < channelSpeaker.length
								? channelSpeaker[channel] : -1;
							double speakerTrim = speaker >= 0
								&& speaker < physicalSpeakerGains.length
								? physicalSpeakerGains[speaker] : 1.0;
							build.earlyTaps.add(rtEarlyTap(hit, channel,
								speaker, tapDelay, pathMeters,
								gain * speakerTrim, config));
							added = true;
						}
						continue;
					}
					if (build.bins.add(channel, tapDelay, hit.dirX(),
						hit.dirY(), hit.dirZ(), gain, hit.high(),
						hit.order(), hit.material(),
						materialScatter(hit.material()), hit.bands())) {
						added = true;
					}
				}
			}
			if (added) {
				connected++;
			}
		}
		return connected;
	}

	/**
	 * Advances the order >= 3 tail. The CUDA ray tracer is the only source for
	 * it: when RT is disabled, unavailable, or yields no taps, the bus
	 * legitimately stays at the published order-2 field (plus scatter).
	 */
	private void stepRtPhase(ClientLevel level, Vec3 listener, Vec3 forward,
							 CinemaClientConfig config) {
		if (audio == null || !config.lateReverb()
			|| publishedOrder < PUBLISHED_ORDER_MIRROR) {
			return;
		}
		if (!config.rayTracingEnabled() || !lateScatteringEnabled(config)
			|| rtGridFailed || !CudaRayTracer.available()) {
			return;
		}
		if (latePathResetPending) {
			// The order-2 field is about to be rebuilt, so an in-flight average
			// describes a field that is already gone.
			rtBuild = null;
			return;
		}
		if (!runRtPhase(level, listener, forward, config)) {
			// Keep the order-2 field and do not re-trace every tick; the next
			// rebuild clears the flag.
			rtGridFailed = true;
		}
	}

	/**
	 * CUDA ray-traced diffuse tail for order >= 3. premium2 and the exact
	 * order-1/2 reflections stay untouched. Each call runs exactly one pass
	 * and folds it into the delay/direction bins; the field is published only
	 * after {@code rayTraceAccumulation} passes, so in-progress ticks keep the
	 * previous taps playing. Returns false only when the build failed; true
	 * also means "one more pass is still needed".
	 */
	private boolean runRtPhase(ClientLevel level, Vec3 listener, Vec3 forward,
							   CinemaClientConfig config) {
		CinemaAudioEngine engine = audio;
		if (engine == null || level == null || listener == null
			|| physicalSpeakerWorldPositions == null
			|| physicalSpeakerWorldPositions.length == 0 || rtGridFailed) {
			return false;
		}
		if (!lateScatteringEnabled(config)) {
			// A/B switch is off: the diffuse field must stay silent. Order >= 3
			// has no exact fallback anymore, so the bus stops at order 2.
			return false;
		}
		int rays = config.rayTraceRays();
		int bounces = config.rayTraceBounces();
		int passes = Math.max(1, config.rayTraceAccumulation());
		try {
			if (rtTracer == null) {
				rtTracer = new CudaRayTracer();
			}
			boolean rebuild = rtGrid == null
				|| rtGridRoomVersion != lastReflectionRoomVersion;
			long gridNanos = 0L;
			if (rebuild) {
				long gridStart = System.nanoTime();
				rtGrid = buildRtGrid(level, listener);
				gridNanos = System.nanoTime() - gridStart;
				if (rtGrid == null) {
					rtGridFailed = true;
					rtBuild = null;
					return false;
				}
				rtTracer.upload(rtGrid);
				rtGridRoomVersion = lastReflectionRoomVersion;
			}
			// One accumulation describes one listener position, one room and
			// one ray budget; anything else is a different field, so restart.
			if (rtBuild != null && (rebuild
				|| rtBuild.passes != passes || rtBuild.rays != rays
				|| rtBuild.bounces != bounces
				|| rtBuild.roomVersion != lastReflectionRoomVersion
				|| rtBuild.listener.distanceToSqr(listener)
					> RT_ACCUM_MOVE_TOLERANCE_SQR)) {
				rtBuild = null;
				rtRestartPending = true;
			}
			if (rtBuild == null) {
				if (rtRestartPending && System.currentTimeMillis()
					- lastLatePathMoveMillis < requiredStableMillis(config)) {
					// Still moving: do not burn a pass per tick on a field that
					// would be discarded again next tick.
					return true;
				}
				rtRestartPending = false;
				if (rtBins == null) {
					rtBins = new RtLateFieldBins();
				}
				rtBins.reset();
				rtBuild = new RtBuild(listener,
					lastReflectionRoomVersion, passes, rays, bounces, rtBins,
					rtSpeakerIndices());
			}
			RtBuild build = rtBuild;
			build.gridNanos += gridNanos;

			List<CudaRayTracer.Speaker> speakers = new ArrayList<>(
				physicalSpeakerWorldPositions.length);
			for (int i = 0; i < physicalSpeakerWorldPositions.length; i++) {
				float[] position = physicalSpeakerWorldPositions[i];
				int channel = physicalSpeakerChannels != null
					&& i < physicalSpeakerChannels.length
					? physicalSpeakerChannels[i] : i;
				if (position == null || channel < 0) {
					continue;
				}
				// Speaker trim and reflection-FIR level are applied on the host.
				speakers.add(new CudaRayTracer.Speaker(position[0],
					position[1], position[2], channel, 1.0f));
			}
			float metersPerBlock = (float) AcousticScale.blocksToMeters(1.0);
			float[] airAlpha = HighFrequencyBands.airAttenuationNepersPerMeter(
				config.airTemperatureC(), config.airHumidityPercent(),
				AirAbsorption.REFERENCE_PRESSURE_KPA);
			long traceStart = System.nanoTime();
			CudaRayTracer.TraceResult trace = rtTracer.traceWithEdr(
				(float) listener.x, (float) listener.y, (float) listener.z,
				rays, bounces, RT_MAX_DISTANCE_METERS, metersPerBlock, speakers,
				nextRtRayOffset(), RT_MIN_ORDER,
				CudaRayTracer.NORM_FOUR_PI_OVER_RAYS, airAlpha);
			CudaRayTracer.Hit[] hits = trace.hits();
			for (int i = 0; i < build.edr.length; i++) {
				build.edr[i] += trace.edr()[i];
			}
			build.traceNanos += System.nanoTime() - traceStart;
			if (hits.length == 0) {
				rtBuild = null;
				return false;
			}
			// Fold this pass into the delay/direction bins; the previously
			// published taps keep playing until the last pass has landed.
			build.connected += foldRtHits(build, hits, listener);
			build.bins.finishPass();
			build.pass++;
			if (build.pass < build.passes) {
				return true;
			}

			long convertStart = System.nanoTime();
			WetLayout.Frame frame = frameFor(listener, forward);
			int[] channelSpeaker = rtChannelSpeakers();
			double[] directMeters = new double[RtLateFieldBins.CHANNELS];
			double[] directDelay = new double[RtLateFieldBins.CHANNELS];
			rtDirectPaths(channelSpeaker, listener, directMeters, directDelay);
			double temperatureC = config.airTemperatureC();
			double humidityPercent = config.airHumidityPercent();
			double pressureKpa = AirAbsorption.REFERENCE_PRESSURE_KPA;
			// Order-1/2 diffuse NEE is published as a real early field before
			// the late bins are inspected, so it survives an empty late field.
			publishReflections();
			if (build.earlyTaps.size() > RT_EARLY_MAX_TAPS) {
				build.earlyTaps.sort(java.util.Comparator.comparingDouble(
					(LateReflectionBus.Tap tap) -> tap.gain()).reversed());
				rtEarlyTaps = List.copyOf(build.earlyTaps.subList(0,
					RT_EARLY_MAX_TAPS));
			} else {
				rtEarlyTaps = List.copyOf(build.earlyTaps);
			}
			rtEarlyReady = !rtEarlyTaps.isEmpty();
			List<RtLateFieldBins.BinTap> binTaps = build.bins.taps(0.0,
				rtGrid == null ? null : rtGrid.materials,
				temperatureC, humidityPercent, pressureKpa);
			if (binTaps.isEmpty() && rtEarlyTaps.isEmpty()) {
				rtBuild = null;
				return false;
			}
			binTaps.sort(java.util.Comparator.comparingDouble(
				RtLateFieldBins.BinTap::gain).reversed());
			List<LateReflectionBus.Tap> candidates = new ArrayList<>();
			double speed = DirectPropagationDelay.SPEED_OF_SOUND;
			for (RtLateFieldBins.BinTap bin : binTaps) {
				int channel = bin.channel();
				int speakerIndex = bin.speaker();
				if (speakerIndex < 0) {
					speakerIndex = channel;
					if (channel >= 0 && channel < channelSpeaker.length) {
						speakerIndex = channelSpeaker[channel];
					}
				}
				float[] world = {bin.direction()[0], bin.direction()[1],
					bin.direction()[2]};
				float[] local = frame.toLocalDirection(world);
				double tapDelay = bin.speaker() >= 0
					&& bin.speakerDelaySeconds() > 0.0
					? bin.speakerDelaySeconds() : bin.delaySeconds();
				String key = "rt:" + channel + ":"
					+ (bin.speaker() >= 0 ? bin.speaker() : -1) + ":"
					+ Math.round(tapDelay * 1_000.0) + ":"
					+ Math.round(local[0] * 20.0) + ":"
					+ Math.round(local[1] * 20.0) + ":"
					+ Math.round(local[2] * 20.0);
				// Same brightness contract as Tap.fromPath: material EQ keeps
				// only the distance term and attaches the three-band filter.
				AcousticMaterial material = materialFor(bin.material());
				// The bin delay is listener-relative; recover the travelled
				// path in metres, then convert to blocks for world geometry.
				double pathMeters;
				if (bin.speaker() >= 0
					&& bin.speakerDelaySeconds() > 0.0) {
					pathMeters = bin.speakerDelaySeconds() * speed;
				} else {
					pathMeters = (tapDelay - directDelay[channel]) * speed
						+ directMeters[channel];
				}
				pathMeters = Math.max(0.0, pathMeters);
				double directivity = 1.0;
				if (bin.speaker() >= 0 && bin.hitDistanceBlocks() > 0.0) {
					Vec3 reflectionPoint = new Vec3(
						listener.x + world[0] * bin.hitDistanceBlocks(),
						listener.y + world[1] * bin.hitDistanceBlocks(),
						listener.z + world[2] * bin.hitDistanceBlocks());
					directivity = rtSpeakerDirectivity(bin.speaker(),
						reflectionPoint, pathMeters, material, config);
				}
				double gain = bin.gain() * directivity;
				if (speakerIndex >= 0
					&& speakerIndex < physicalSpeakerGains.length) {
					gain *= physicalSpeakerGains[speakerIndex];
				}
				boolean materialEq = config.lateMaterialEq();
				double damping = Math.max(2_000.0, materialEq
					? 12_000.0 - 150.0 * pathMeters
					: 12_000.0 - 6_000.0 * bin.high()
						- 150.0 * pathMeters);
				MaterialReflectionFilter filter = materialEq && material != null
					? MaterialReflectionFilter.of(material,
						CinemaAudioEngine.SAMPLE_RATE)
					: MaterialReflectionFilter.FLAT;
				// Pan weights are assigned once in engineTaps() via the wet
				// layout; passing null avoids a duplicate Vbap.pan here.
				candidates.add(new LateReflectionBus.Tap(channel, tapDelay, gain,
					damping, world,
					bin.speaker() >= 0 ? new int[]{bin.speaker()} : null,
					bin.speaker() >= 0 ? new float[]{1.0f} : null, key,
					filter, Math.min(4, bin.order()), bin.bands()));
			}
			if (candidates.isEmpty() && rtEarlyTaps.isEmpty()) {
				rtBuild = null;
				return false;
			}
			candidates.sort(java.util.Comparator.comparingDouble(
				(LateReflectionBus.Tap tap) -> tap.gain()).reversed());
			int keep = Math.min(RT_TAP_CANDIDATES, candidates.size());
			List<LateReflectionBus.Tap> rtTaps = new ArrayList<>(keep);
			for (int i = 0; i < keep; i++) {
				rtTaps.add(candidates.get(i));
			}
			double rtPower = 0.0;
			double rtMax = 0.0;
			for (LateReflectionBus.Tap tap : rtTaps) {
				double gain = tap.gain();
				rtPower += gain * gain;
				rtMax = Math.max(rtMax, gain);
			}

			List<LateReflectionBus.Tap> combined = new ArrayList<>(
				latePathTaps.size() + rtTaps.size());
			combined.addAll(latePathTaps);
			combined.addAll(rtTaps);
			rebuildScatterTaps(config.lateMaterialEq());
			tapListener = listener;
			tapForward = forward;
			currentLateTaps = withScatter(combined);
			rtTailProfile = tailProfileFromEdr(build.edr);
			engineTaps(currentLateTaps);
			publishedOrder = PUBLISHED_ORDER_RT;
			lastScatterRefreshMillis = System.currentTimeMillis();
			CinemaLog.info(CinemaLog.RECEIVER,
				"{}: late bus publishedOrder=3 solver=raytrace order>=3 rays={} "
					+ "bounces={} passes={} connected={} taps={} maxGain={} "
					+ "powerDb={} grid={}x{}x{} gridMs={} traceMs={} "
					+ "convertMs={} totalMs={} earlyDiffuse={} tail={}",
				receiverPos.toShortString(), rays, bounces, build.passes,
				build.connected, rtTaps.size(),
				String.format(java.util.Locale.ROOT, "%.4f", rtMax),
				String.format(java.util.Locale.ROOT, "%.1f",
					10.0 * Math.log10(Math.max(1.0e-12, rtPower))),
				rtGrid.sizeX, rtGrid.sizeY, rtGrid.sizeZ,
				build.gridNanos / 1.0e6, build.traceNanos / 1.0e6,
				(System.nanoTime() - convertStart) / 1.0e6,
				(System.nanoTime() - build.startNanos) / 1.0e6,
				rtEarlyTaps.size(), tailSummary(rtTailProfile));
			rtBuild = null;
			return true;
		} catch (Throwable t) {
			rtGridFailed = true;
			rtBuild = null;
			CinemaLog.warn(CinemaLog.RECEIVER,
				"{}: CUDA ray tracing failed, keeping order-2 late field: {}",
				receiverPos.toShortString(), t.toString());
			return false;
		}
	}

	private AcousticVoxelGrid buildRtGrid(ClientLevel level, Vec3 listener) {
		RoomAcousticSnapshot snapshot = AcousticScene.snapshot();
		AcousticRoom room = snapshot == null ? null : snapshot.room();
		if (room != null && !room.valid()) {
			room = null;
		}
		int minBuildHeight = level.getMinBuildHeight();
		int maxBuildHeight = level.getMaxBuildHeight() - 1;
		int[] bounds = rtGridBounds(listener.x, listener.y, listener.z,
			physicalSpeakerWorldPositions, room, minBuildHeight,
			maxBuildHeight, RT_GRID_MARGIN);
		long cells = cellCount(bounds);
		if (cells > AcousticVoxelGrid.MAX_CELLS && room != null) {
			// Do not fall back to a listener/speaker box: that cuts through
			// the room and makes the kernel treat outside-grid as clear air.
			// Keep the CPU/order-2 late path instead of tracing a false room.
			CinemaLog.warn(CinemaLog.RECEIVER,
				"{}: ray-trace grid with room bounds too large ({} cells), "
					+ "disabling RT for this room",
				receiverPos.toShortString(), cells);
			return null;
		}
		if (cells <= 0 || cells > AcousticVoxelGrid.MAX_CELLS) {
			CinemaLog.warn(CinemaLog.RECEIVER,
				"{}: ray-trace grid too large ({} cells), skipping",
				receiverPos.toShortString(), cells);
			return null;
		}
		AcousticVoxelGrid grid = AcousticVoxelGrid.from(level, bounds[0],
			bounds[1], bounds[2], bounds[3], bounds[4], bounds[5]);
		int startX = (int) Math.floor(listener.x - grid.originX);
		int startY = (int) Math.floor(listener.y - grid.originY);
		int startZ = (int) Math.floor(listener.z - grid.originZ);
		return grid.connectedAirOnly(startX, startY, startZ);
	}

	/**
	 * Inclusive voxel bounds for the RT grid: listener + speakers, optionally
	 * unioned with the detected room box, then grown by {@code margin} and
	 * clamped to the build height. Returns null when the box is empty.
	 */
	static int[] rtGridBounds(double listenerX, double listenerY,
							  double listenerZ, float[][] speakerPositions,
							  AcousticRoom room, int minBuildHeight,
							  int maxBuildHeight, int margin) {
		double minX = listenerX;
		double maxX = listenerX;
		double minY = listenerY;
		double maxY = listenerY;
		double minZ = listenerZ;
		double maxZ = listenerZ;
		if (speakerPositions != null) {
			for (float[] position : speakerPositions) {
				if (position == null) {
					continue;
				}
				minX = Math.min(minX, position[0]);
				maxX = Math.max(maxX, position[0]);
				minY = Math.min(minY, position[1]);
				maxY = Math.max(maxY, position[1]);
				minZ = Math.min(minZ, position[2]);
				maxZ = Math.max(maxZ, position[2]);
			}
		}
		if (room != null && room.valid()) {
			Vec3 acousticMin = room.acousticMin();
			Vec3 acousticMax = room.acousticMax();
			minX = Math.min(minX, acousticMin.x);
			maxX = Math.max(maxX, acousticMax.x);
			minY = Math.min(minY, acousticMin.y);
			maxY = Math.max(maxY, acousticMax.y);
			minZ = Math.min(minZ, acousticMin.z);
			maxZ = Math.max(maxZ, acousticMax.z);
		}
		int x0 = (int) Math.floor(minX) - margin;
		int x1 = (int) Math.ceil(maxX) + margin;
		int z0 = (int) Math.floor(minZ) - margin;
		int z1 = (int) Math.ceil(maxZ) + margin;
		int y0 = Math.max(minBuildHeight, (int) Math.floor(minY) - margin);
		int y1 = Math.min(maxBuildHeight, (int) Math.ceil(maxY) + margin);
		if (x1 < x0 || y1 < y0 || z1 < z0) {
			return null;
		}
		return new int[]{x0, y0, z0, x1, y1, z1};
	}

	private static long cellCount(int[] bounds) {
		if (bounds == null) {
			return 0L;
		}
		return (long) (bounds[3] - bounds[0] + 1)
			* (bounds[4] - bounds[1] + 1)
			* (bounds[5] - bounds[2] + 1);
	}

	/** Resolves a voxel material index for the tap filter. */
	private AcousticMaterial materialFor(int index) {
		if (rtGrid == null || rtGrid.materials == null || index < 0
			|| index >= rtGrid.materials.size()) {
			return null;
		}
		return rtGrid.materials.get(index);
	}

	/** Drops RT taps that duplicate a discrete premium path. */

	/**
	 * Mirrors {@code LateReflectionBus.setTaps}: invalid taps are discarded and
	 * the bus keeps only its strongest {@code LATE_BUS_MAX_TAPS}. Reporting the
	 * published list size alone hides taps that never reach the bus.
	 */
	private int effectiveBusTaps(List<LateReflectionBus.Tap> taps) {
		if (taps == null || taps.isEmpty()) {
			return 0;
		}
		double maxDelay = Math.min(lateBusMaxDelaySeconds,
			CinemaAudioEngine.lateBusMaxDelaySeconds());
		int valid = 0;
		for (LateReflectionBus.Tap tap : taps) {
			if (tap != null && tap.delaySeconds() < maxDelay) {
				valid++;
			}
		}
		return Math.min(valid, CinemaAudioEngine.LATE_BUS_MAX_TAPS);
	}

	/**
	 * Publishes the fallback specular sources only while the unified RIR matrix
	 * is not ready. Once the matrix exists, all reflections are rendered by
	 * {@code LateRirPath} and no per-source early reflections are published.
	 */
	private void publishReflections() {
		CinemaAudioEngine engine = audio;
		boolean unified = engine != null && CinemaAudioEngine.lateRirEnabled()
			&& engine.exportLateMatrix() != null;
		currentReflectionSources = unified ? List.of() : specularReflections;
		if (engine != null) {
			engine.setReflections(currentReflectionSources);
		}
	}

	/**
	 * Replaces any existing {@code scatter:*} / {@code early:*} / {@code rtdiff:*}
	 * taps with the latest early lists while preserving the base late taps.
	 */
	private List<LateReflectionBus.Tap> withScatter(
		List<LateReflectionBus.Tap> base) {
		List<LateReflectionBus.Tap> source = base == null ? List.of() : base;
		boolean hasScatter = false;
		for (LateReflectionBus.Tap tap : source) {
			if (isScatterTap(tap)) {
				hasScatter = true;
				break;
			}
		}
		if (scatterTaps.isEmpty() && earlySpecularTaps.isEmpty()
			&& diffractionTaps.isEmpty() && rtEarlyTaps.isEmpty()
			&& gpuSpecularLateTaps.isEmpty() && !hasScatter) {
			return source;
		}
		List<LateReflectionBus.Tap> merged = new ArrayList<>(
			source.size() + scatterTaps.size() + earlySpecularTaps.size()
				+ diffractionTaps.size() + rtEarlyTaps.size()
				+ gpuSpecularLateTaps.size());
		for (LateReflectionBus.Tap tap : source) {
			if (!isScatterTap(tap)) {
				merged.add(tap);
			}
		}
		merged.addAll(scatterTaps);
		merged.addAll(earlySpecularTaps);
		merged.addAll(diffractionTaps);
		merged.addAll(rtEarlyTaps);
		merged.addAll(gpuSpecularLateTaps);
		return List.copyOf(merged);
	}

	private static boolean isScatterTap(LateReflectionBus.Tap tap) {
		return tap.key().startsWith("scatter:")
			|| tap.key().startsWith("diffuse:")
			|| tap.key().startsWith("diff:")
			|| tap.key().startsWith("early:")
			|| tap.key().startsWith("spec:")
			|| tap.key().startsWith("rtearly:")
			|| tap.key().startsWith("rtdiff:");
	}

	/**
	 * Refreshes the diffuse send even when the late path solver is in a steady
	 * state and does not republish the exact or ray-traced taps.
	 */
	private void refreshScatterTaps() {
		if (audio == null) {
			return;
		}
		// Republishing the merged bus rebuilds the whole wet layout and repans
		// every tap (~900), so a diffuse-bed change must not run at the 5-10 Hz
		// reflection cadence. 750 ms keeps the bed responsive without a spike.
		long now = System.currentTimeMillis();
		if (now - lastScatterRefreshMillis < SCATTER_REFRESH_MILLIS) {
			return;
		}
		lastScatterRefreshMillis = now;
		List<LateReflectionBus.Tap> merged = withScatter(currentLateTaps);
		if (merged.equals(currentLateTaps)) {
			return;
		}
		currentLateTaps = merged;
		engineTaps(currentLateTaps);
	}

	private void engineTaps(List<LateReflectionBus.Tap> taps) {
		CinemaAudioEngine engine = audio;
		if (engine == null) {
			return;
		}
		long now = System.currentTimeMillis();
		WetLayout.Frame frame = wetFrame();
		boolean physicalLate = CinemaAudioEngine.lateRirEnabled();
		wetLayoutBuilder.setGhostsEnabled(!physicalLate);
		WetLayout.Layout layout = wetLayoutBuilder.build(taps,
			physicalSpeakerWorldPositions, physicalSpeakerChannels,
			frame, now);
		lastWetLayout = layout;
		lastWetPointCount = layout.pointCount();
		lastWetPhysicalCount = layout.physicalCount();
		lastWetActiveCount = layout.activeCount();
		updateDebugSources(layout);
		if (now - lastWetLayoutLogMillis >= 5_000L) {
			lastWetLayoutLogMillis = now;
			CinemaLog.info(CinemaLog.RECEIVER,
				"{}: wet points={} physical={} active={} ghosts={} taps={}",
				receiverPos.toShortString(), lastWetPointCount,
				lastWetPhysicalCount, lastWetActiveCount,
				Math.max(0, lastWetActiveCount - lastWetPhysicalCount),
				taps.size());
		}
		List<LateReflectionBus.Tap> rendered = new ArrayList<>(taps.size());
		for (LateReflectionBus.Tap tap : taps) {
			if (tap == null) {
				continue;
			}
			if (tap.channel() == Vbap.LFE_CHANNEL
				&& (tap.key().startsWith("scatter:")
					|| tap.key().startsWith("rt:"))) {
				int[] lfe = layout.lfeIndices();
				if (lfe.length > 0) {
					int[] outputs = physicalLate
						? sourceIndices(layout, lfe) : lfe;
					if (outputs.length > 0) {
						float weight = (float) (1.0 / Math.sqrt(outputs.length));
						float[] weights = new float[outputs.length];
						java.util.Arrays.fill(weights, weight);
						rendered.add(tap.withOutput(outputs, weights));
					}
				}
				continue;
			}
			boolean directional = isDirectional(tap.direction());
			// RT taps carry the exact physical speaker that received the ray.
			// Keep that identity instead of re-panning them through VBAP.
			if ((tap.key().startsWith("rt:")
				|| tap.key().startsWith("rtearly:"))
				&& tap.outputChannels().length == 1
				&& tap.outputWeights().length == 1
				&& tap.outputWeights()[0] > 0.999f) {
				int point = layout.pointForSource(tap.outputChannels()[0]);
				if (point >= 0 && layout.isActive(point)) {
					rendered.add(tap.withOutput(new int[]{point},
						new float[]{1.0f}));
					continue;
				}
			}
			// Taps store world-space directions; VBAP consumes listener space.
			// A rigid listener rotation keeps every pan weight identical, so
			// this conversion only happens when the tap set is (re)built.
			Vbap.Weights weights = layout.pan(
				frame.toLocalDirection(tap.direction()), directional);
			if (physicalLate) {
				weights = remapToSources(layout, weights);
			}
			if (weights.isEmpty()) {
				continue;
			}
			rendered.add(tap.withOutput(weights.channels(),
				weights.weights()));
		}
		engine.setWetLayout(layout.pointCount(), layout.positions(),
			layout.lfeIndices());
		float floorAmplitude = 0.0f;
		engineLateTaps = List.copyOf(rendered);
		engineLateMaxDelaySeconds = lateBusMaxDelaySeconds;
		engineLateMinGain = floorAmplitude;
		engine.setLateReflectionTaps(List.copyOf(rendered),
			lateBusMaxDelaySeconds, floorAmplitude, rtTailProfile);
	}

	private static int[] sourceIndices(WetLayout.Layout layout, int[] points) {
		int[] result = new int[points.length];
		int count = 0;
		for (int point : points) {
			int source = layout.sourceIndex(point);
			if (source < 0) {
				continue;
			}
			boolean seen = false;
			for (int i = 0; i < count; i++) {
				if (result[i] == source) {
					seen = true;
					break;
				}
			}
			if (!seen) {
				result[count++] = source;
			}
		}
		return java.util.Arrays.copyOf(result, count);
	}

	private static Vbap.Weights remapToSources(WetLayout.Layout layout,
												Vbap.Weights weights) {
		int[] channels = weights.channels();
		float[] values = weights.weights();
		int[] outputs = new int[channels.length];
		float[] outputWeights = new float[channels.length];
		int count = 0;
		for (int i = 0; i < channels.length; i++) {
			int source = layout.sourceIndex(channels[i]);
			if (source < 0) {
				continue;
			}
			int existing = -1;
			for (int j = 0; j < count; j++) {
				if (outputs[j] == source) {
					existing = j;
					break;
				}
			}
			if (existing >= 0) {
				outputWeights[existing] += values[i];
			} else {
				outputs[count] = source;
				outputWeights[count] = values[i];
				count++;
			}
		}
		if (count == 0) {
			return new Vbap.Weights(new int[0], new float[0]);
		}
		double sum = 0.0;
		for (int i = 0; i < count; i++) {
			sum += outputWeights[i] * outputWeights[i];
		}
		float norm = sum > 0.0 ? (float) Math.sqrt(sum) : 1.0f;
		for (int i = 0; i < count; i++) {
			outputWeights[i] /= norm;
		}
		return new Vbap.Weights(java.util.Arrays.copyOf(outputs, count),
			java.util.Arrays.copyOf(outputWeights, count));
	}

	private WetLayout.Frame wetFrame() {
		Vec3 listener = tapListener != null ? tapListener : debugListener;
		Vec3 forward = tapForward != null ? tapForward : debugForward;
		return frameFor(listener, forward);
	}

	private static WetLayout.Frame frameFor(Vec3 listener, Vec3 forward) {
		if (listener == null || forward == null) {
			return WetLayout.Frame.identity();
		}
		Vec3 right = forward.cross(new Vec3(0.0, 1.0, 0.0));
		if (right.lengthSqr() < 1.0e-6) {
			right = new Vec3(1.0, 0.0, 0.0);
		} else {
			right = right.normalize();
		}
		return new WetLayout.Frame(
			new float[]{(float) listener.x, (float) listener.y,
				(float) listener.z},
			new float[]{(float) right.x, (float) right.y, (float) right.z},
			new float[]{0.0f, 1.0f, 0.0f},
			new float[]{(float) forward.x, (float) forward.y,
				(float) forward.z});
	}

	/**
	 * Reprices only the listener-relative representation when the player turns.
	 * Reflection geometry, delays, gains and the tap list are unchanged; no path
	 * solver runs and no tap is rewritten.
	 *
	 * <p>Taps and the wet layout keep world-space directions/positions, and a
	 * rigid listener rotation leaves every VBAP weight identical. Only the
	 * OpenAL source positions (reflection sources and wet points) are moved into
	 * the new listener frame, which is O(sources + points) instead of O(taps).
	 */
	private void updateReflectionOrientation(Vec3 listener, Vec3 forward) {
		if (tapListener == null || tapForward == null
			|| listener == null || forward == null) {
			return;
		}
		if (forward.dot(tapForward) >= 1.0 - 1.0e-5) {
			return;
		}
		WetLayout.Frame oldFrame = frameFor(tapListener, tapForward);
		WetLayout.Frame newFrame = frameFor(listener, forward);
		premiumOrder2Sources = rotateSources(premiumOrder2Sources,
			oldFrame, newFrame);
		if (!currentReflectionSources.isEmpty()) {
			currentReflectionSources = rotateSources(currentReflectionSources,
				oldFrame, newFrame);
			if (audio != null) {
				audio.setReflections(currentReflectionSources);
			}
		}
		tapListener = listener;
		tapForward = forward;
		refreshWetLayoutFrame(newFrame);
		debugListener = listener;
		debugForward = forward;
		if (lastWetLayout != null) {
			updateDebugSources(lastWetLayout);
		}
	}

	/** Moves the wet points into a new listener frame without rebuilding taps. */
	private void refreshWetLayoutFrame(WetLayout.Frame frame) {
		CinemaAudioEngine engine = audio;
		WetLayout.Layout layout = lastWetLayout;
		if (engine == null || layout == null) {
			return;
		}
		engine.setWetLayout(layout.pointCount(),
			layout.localPositions(frame), layout.lfeIndices());
	}

	private static List<ReflectionSource> rotateSources(
		List<ReflectionSource> sources, WetLayout.Frame oldFrame,
		WetLayout.Frame newFrame) {
		if (sources == null || sources.isEmpty()) {
			return List.of();
		}
		List<ReflectionSource> rotated = new ArrayList<>(sources.size());
		for (ReflectionSource source : sources) {
			float[] world = oldFrame.toWorld(new float[]{
				source.x(), source.y(), source.z()});
			float[] local = newFrame.toLocal(world);
			rotated.add(new ReflectionSource(source.key(), source.channel(),
				local[0], local[1], local[2], source.gain(),
				source.delaySeconds(), source.filter()));
		}
		return List.copyOf(rotated);
	}

	private void updateDebugSources(WetLayout.Layout layout) {
		if (!AvReceiverPlaybackManager.sourceDebugEnabled()) {
			debugSources = List.of();
			return;
		}
		Vec3 listener = debugListener;
		Vec3 forward = debugForward;
		if (listener == null || forward == null) {
			debugSources = List.of();
			return;
		}
		WetLayout.Frame frame = wetFrame();
		List<SourceDebugPoint> points = new ArrayList<>(
			layout.pointCount() + 128);
		for (WetLayout.Point point : layout.points()) {
			Vec3 world = new Vec3(point.position()[0], point.position()[1],
				point.position()[2]);
			boolean physical = point.kind() == WetLayout.Kind.SPEAKER;
			boolean lfe = point.kind() == WetLayout.Kind.LFE;
			if (!physical && !lfe && point.active()) {
				world = clampDebugPoint(world);
			}
			SourceDebugPoint.Kind kind = physical
				? SourceDebugPoint.Kind.WET_PHYSICAL
				: lfe ? SourceDebugPoint.Kind.WET_LFE
					: SourceDebugPoint.Kind.WET_GHOST;
			points.add(new SourceDebugPoint(world, kind, point.order(),
				point.index(), point.active(), receiverPos,
				"wet:" + point.index()));
		}
		CinemaAudioEngine engine = audio;
		if (engine != null) {
			for (CinemaAudioEngine.DebugSource source : engine.debugSources()) {
				float[] world = frame.toWorld(source.position());
				Vec3 point = new Vec3(world[0], world[1], world[2]);
				SourceDebugPoint.Kind kind = source.direct()
					? SourceDebugPoint.Kind.DIRECT
					: SourceDebugPoint.Kind.REFLECTION;
				if (kind == SourceDebugPoint.Kind.REFLECTION) {
					point = clampDebugPoint(point);
				}
				points.add(new SourceDebugPoint(point, kind, source.order(),
					-1, true, receiverPos, source.key()));
			}
		}
		debugSources = List.copyOf(points);
	}

	/**
	 * Keeps a virtual ghost marker inside the first room boundary so it is not
	 * hidden inside or behind a wall. The marker still shows the correct
	 * arrival direction; only its display radius is shortened.
	 */
	private Vec3 clampDebugPoint(Vec3 point) {
		ClientLevel level = debugLevel;
		Vec3 origin = debugListener;
		Minecraft client = Minecraft.getInstance();
		if (level == null || origin == null || client.player == null) {
			return point;
		}
		Vec3 delta = point.subtract(origin);
		double length = delta.length();
		if (length < 0.3) {
			return point;
		}
		BlockHitResult hit = level.clip(new ClipContext(origin, point,
			ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE,
			client.player));
		if (hit.getType() != HitResult.Type.BLOCK) {
			return point;
		}
		double distance = origin.distanceTo(hit.getLocation());
		double display = Math.max(0.3, Math.min(length, distance - 0.2));
		return origin.add(delta.normalize().scale(display));
	}

	public List<SourceDebugPoint> debugSources() {
		return debugSources;
	}

	private static boolean isDirectional(float[] direction) {
		if (direction == null || direction.length < 3) {
			return false;
		}
		double x = direction[0];
		double y = direction[1];
		double z = direction[2];
		return x * x + y * y + z * z > 1.0e-12;
	}

	/**
	 * Discards the current late-path build so the next {@link #stepLatePhase}
	 * restarts at the exact order-2 mirrors and then re-runs the RT tail.
	 */
	private void resetLatePathBuild() {
		latePathBuildActive = false;
		order2Publish = null;
		publishedOrder = PUBLISHED_ORDER_NONE;
		latePathCandidates.clear();
		order2Scatter = List.of();
		order2RayTaps = List.of();
		latePathNextSource = 0;
		latePathSession = null;
		latePathRequest = null;
		latePathTaps = List.of();
		latePathBuildStartMillis = 0L;
		latePathBuildNanos = 0L;
		// A multi-pass RT accumulation belongs to the previous listener
		// position / room; drop it instead of publishing a stale average.
		rtBuild = null;
		rtRestartPending = false;
	}

	private static String sourceKey(SpeakerBlockEntity speaker) {
		return speaker == null ? "" : Long.toString(speaker.getBlockPos().asLong());
	}

	private static SpeakerDataProfile speakerProfile(SpeakerBlockEntity speaker) {
		SpeakerDataRegistry.SpeakerSettings settings =
			SpeakerDataAssignments.settingsFor(speaker);
		return SpeakerDataRegistry.find(speaker.type(), settings.profileId());
	}

	private static SubwooferBand subwooferBand(SpeakerBlockEntity speaker,
											   SpeakerDataProfile profile) {
		if (speaker == null || profile == null || !profile.isSubwoofer()) {
			return null;
		}
		SpeakerDataRegistry.SpeakerSettings settings =
			SpeakerDataAssignments.settingsFor(speaker);
		return new SubwooferBand(settings.lowHz(), settings.highHz());
	}

	private static float speakerGain(SpeakerBlockEntity speaker) {
		double db = speaker.levelDb() + SpeakerDataAssignments.settingsFor(speaker).gainDb();
		double linear = Math.pow(10.0, db / 20.0);
		double max = Math.pow(10.0, SpeakerBlockEntity.MAX_LEVEL_DB / 20.0);
		return (float) Math.max(0.0, Math.min(max, linear));
	}

	/**
	 * Detects effective speaker level/profile changes. The late-bus and premium
	 * sources bake this gain into their published taps, so a steady-state
	 * listener would otherwise keep the old level until it moved.
	 */
	private boolean updateSpeakerSettingsHash(List<SpeakerRoute> speakers) {
		long hash = 0x9E3779B97F4A7C15L;
		for (SpeakerRoute route : speakers) {
			SpeakerBlockEntity speaker = route.speaker();
			long part = route.channel() + 1L;
			part = part * 31L + speaker.getBlockPos().asLong();
			SpeakerDataRegistry.SpeakerSettings settings =
				SpeakerDataAssignments.settingsFor(speaker);
			SpeakerDataProfile profile = SpeakerDataRegistry.find(
				speaker.type(), settings.profileId());
			Vec3 position = speaker.acousticFrontPosition();
			Vec3 forward = speaker.acousticForward();
			part = part * 31L + Double.doubleToLongBits(speaker.levelDb());
			part = part * 31L + settings.profileId().hashCode();
			part = part * 31L + (profile == null ? 0
				: System.identityHashCode(profile));
			part = part * 31L + Double.doubleToLongBits(settings.gainDb());
			part = part * 31L + Double.doubleToLongBits(settings.lowHz());
			part = part * 31L + Double.doubleToLongBits(settings.highHz());
			part = part * 31L + Double.doubleToLongBits(position.x);
			part = part * 31L + Double.doubleToLongBits(position.y);
			part = part * 31L + Double.doubleToLongBits(position.z);
			part = part * 31L + Double.doubleToLongBits(forward.x);
			part = part * 31L + Double.doubleToLongBits(forward.y);
			part = part * 31L + Double.doubleToLongBits(forward.z);
			hash = Long.rotateLeft(hash ^ part, 27) * 0x9E3779B97F4A7C15L;
		}
		if (hash == lastSpeakerSettingsHash) {
			return false;
		}
		lastSpeakerSettingsHash = hash;
		return true;
	}

	private static float overallGain(CommonAcousticFirProfile profile) {
		double db = CommonAcousticFirDesigner.overallDb(profile);
		return (float) Math.pow(10.0, db / 20.0);
	}

	private static float[] toListenerSpace(Vec3 relative, Vec3 forward) {
		Vec3 up = new Vec3(0.0, 1.0, 0.0);
		Vec3 right = forward.cross(up);
		if (right.lengthSqr() < 1.0e-6) {
			right = new Vec3(1.0, 0.0, 0.0);
		} else {
			right = right.normalize();
		}
		return new float[]{
			(float) relative.dot(right),
			(float) relative.y,
			(float) -relative.dot(forward),
		};
	}

	/** Normalizes a world-space offset into a unit direction (zero-safe). */
	private static float[] toWorldDirection(Vec3 relative) {
		if (relative == null) {
			return new float[3];
		}
		double length = relative.length();
		if (!Double.isFinite(length) || length < 1.0e-9) {
			return new float[3];
		}
		return new float[]{
			(float) (relative.x / length),
			(float) (relative.y / length),
			(float) (relative.z / length),
		};
	}

	private static Point3 pointOf(Vec3 point) {
		return new Point3(point.x, point.y, point.z);
	}

	private static double sq(double value) {
		return value * value;
	}

	/** Converts a metre threshold to the squared block distance used by Vec3. */
	private static double thresholdSqrBlocks(double meters) {
		return sq(AcousticScale.metersToBlocks(meters));
	}

	private static double expectedPosition(ClientLevel level, AvReceiverBlockEntity receiver) {
		double expected = receiver.positionSeconds();
		if (receiver.state() == AvReceiverBlockEntity.State.PLAYING) {
			long elapsed = Math.max(0L, level.getGameTime() - receiver.stateChangedGameTime());
			expected += elapsed / 20.0;
		}
		if (receiver.durationSeconds() > 0.0) {
			expected = Math.min(expected, receiver.durationSeconds());
		}
		return Math.max(0.0, expected);
	}
}

