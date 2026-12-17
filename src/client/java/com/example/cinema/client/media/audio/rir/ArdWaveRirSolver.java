package com.example.cinema.client.media.audio.rir;

import com.example.cinema.CinemaLog;
import com.example.cinema.client.media.audio.AcousticScale;
import com.example.cinema.client.media.audio.acoustics.scene.AcousticSpeaker;
import com.example.cinema.client.media.audio.acoustics.truth.AcousticSceneAnalysis;
import com.example.cinema.client.media.audio.acoustics.truth.AcousticSceneTruth;
import com.example.cinema.client.media.audio.dsp.ArdCudaSolver;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;

/**
 * R5 single-box Adaptive Rectangular Decomposition solver.
 *
 * <p>The room is the detected box from the scene; the modal update is exact
 * for a damped oscillator, so the time step is limited only by the output
 * sample rate. Wall losses use the PFFDTD 11-branch surface impedance when
 * all six walls have material DEFs; otherwise the room's low-band RT60 is
 * used as a uniform fallback.
 *
 * <p>{@link #solveAll} prepares the room once and renders one RIR per source.
 * The solve runs on the background RIR worker and uses the CUDA time-chunked
 * kernel when available, with a CPU recurrence fallback.
 */
public final class ArdWaveRirSolver implements WaveRirSolver {
	private static final double SOUND_SPEED = 343.0;
	/** Solver cells per wavelength at {@code fc}; shared by the box planner. */
	public static final double PPW = 2.5;
	private static final double MIN_DECAY_SECONDS = 0.05;
	/**
	 * Default solver bandwidth. This is deliberately above the 521 Hz
	 * playback crossover so the modal grid and source pulse cover the LR4
	 * transition instead of ending at it. It is not a brick-wall cutoff.
	 */
	public static final double DEFAULT_FC_HZ = 700.0;
	/** M0 native (un-normalised) FL RIR peak; the R3 low-path level reference. */
	public static final float NATIVE_PEAK = 0.004063109f;

	private final Vec3 sourceBlocks;

	public ArdWaveRirSolver(Vec3 sourceBlocks) {
		if (sourceBlocks == null) {
			throw new IllegalArgumentException("source must not be null");
		}
		this.sourceBlocks = sourceBlocks;
	}

	@Override
	public String id() {
		return "ard:single-box";
	}

	@Override
	public boolean available() {
		return true;
	}

	@Override
	public SpatialRir solve(RirRequest request) {
		Prepared prepared = prepare(request);
		float[] raw = prepared.renderRaw(prepared.local(sourceBlocks));
		normalizePeak(raw);
		return prepared.toRir(raw);
	}

	/** Renders one RIR per scene speaker. Prepares the room only once. */
	public List<SpatialRir> solveAll(RirRequest request) {
		List<Vec3> sources = new ArrayList<>();
		for (AcousticSpeaker speaker : request.speakers()) {
			sources.add(speaker.position());
		}
		return solveAll(request, sources);
	}

	/** Renders one RIR per explicit block-space source position. */
	public List<SpatialRir> solveAll(RirRequest request, List<Vec3> sources) {
		Prepared prepared = prepare(request);
		List<float[]> raw = new ArrayList<>(sources.size());
		double peak = 0.0;
		for (Vec3 source : sources) {
			float[] ir = prepared.renderRaw(prepared.local(source));
			raw.add(ir);
			for (float value : ir) {
				peak = Math.max(peak, Math.abs(value));
			}
		}
		float scale = peak > 0.0 ? (float) (NATIVE_PEAK / peak) : 0.0f;
		List<SpatialRir> result = new ArrayList<>(sources.size());
		for (float[] ir : raw) {
			for (int i = 0; i < ir.length; i++) {
				ir[i] *= scale;
			}
			result.add(prepared.toRir(ir));
		}
		return result;
	}

	private static void normalizePeak(float[] ir) {
		double peak = 0.0;
		for (float value : ir) {
			peak = Math.max(peak, Math.abs(value));
		}
		if (peak > 0.0) {
			float scale = (float) (1.0 / peak);
			for (int i = 0; i < ir.length; i++) {
				ir[i] *= scale;
			}
		}
	}

	private static Prepared prepare(RirRequest request) {
		AcousticSceneAnalysis room = request.analysis();
		if (!room.valid()) {
			throw new IllegalStateException("room is not valid");
		}
		double scale = AcousticScale.metersPerBlock();
		Vec3 roomMin = room.acousticMin();
		Vec3 roomMax = room.acousticMax();
		double lengthX = AcousticScale.blocksToMeters(
			roomMax.x - roomMin.x);
		double lengthY = AcousticScale.blocksToMeters(
			roomMax.y - roomMin.y);
		double lengthZ = AcousticScale.blocksToMeters(
			roomMax.z - roomMin.z);
		if (!(lengthX > 0.0) || !(lengthY > 0.0) || !(lengthZ > 0.0)) {
			throw new IllegalStateException("empty room box");
		}
		CinemaLog.info(CinemaLog.AUDIO,
			"ARD acoustic box: {} (detected {})",
			room.acousticSizeLabel(), room.sizeLabel());
		double fc = Math.max(20.0, Math.min(request.fcHz(), 2_000.0));
		double dx = SOUND_SPEED / (fc * PPW);
		int nx = Math.max(2, (int) Math.round(lengthX / dx));
		int ny = Math.max(2, (int) Math.round(lengthY / dx));
		int nz = Math.max(2, (int) Math.round(lengthZ / dx));
		int modes = nx * ny * nz;
		// fc is not a brick-wall cutoff: it sets the modal-grid spacing and
		// the Gaussian source width. Log the actual highest axial mode so the
		// usable band can be judged from the game log.
		CinemaLog.info(CinemaLog.AUDIO,
			"ARD modal grid: fc {} Hz, {}x{}x{}={} modes, max axial {}/{}/{} Hz",
			Math.round(fc), nx, ny, nz, modes,
			Math.round(0.5 * SOUND_SPEED * (nx - 1) / lengthX),
			Math.round(0.5 * SOUND_SPEED * (ny - 1) / lengthY),
			Math.round(0.5 * SOUND_SPEED * (nz - 1) / lengthZ));
		double t60 = Double.isFinite(room.rt60Low()) && room.rt60Low() > 0.0
			? room.rt60Low() : 0.5;
		double uniformSigma = Math.log(1000.0) / Math.max(t60,
			MIN_DECAY_SECONDS);
		ArdImpedanceModel.WallModel impedance =
			ArdImpedanceModel.forRoom(room, lengthX, lengthY, lengthZ);
		if (impedance != null) {
			CinemaLog.info(CinemaLog.AUDIO,
				"ARD damping: per-surface H5 impedance");
		} else {
			CinemaLog.info(CinemaLog.AUDIO,
				"ARD damping: uniform RT60 {} s", t60);
		}
		double dt = 1.0 / request.sampleRate();
		double[] w2 = new double[modes];
		double[] a = new double[modes];
		double[] b = new double[modes];
		double[] d = new double[modes];
		double[] f = new double[modes];
		double[] cp = new double[modes];
		double[] cv = new double[modes];
		int index = 0;
		for (int kz = 0; kz < nz; kz++) {
			double cz = Math.PI * kz / lengthZ;
			for (int ky = 0; ky < ny; ky++) {
				double cy = Math.PI * ky / lengthY;
				for (int kx = 0; kx < nx; kx++) {
					double cx = Math.PI * kx / lengthX;
					double w = SOUND_SPEED * SOUND_SPEED
						* (cx * cx + cy * cy + cz * cz);
					w2[index] = w;
					double sigma = uniformSigma;
					double w2a = w;
					if (impedance != null) {
						ArdImpedanceModel.Damping damping = impedance.damping(
							w, kx, ky, kz);
						sigma = damping.sigma();
						double omega = Math.max(Math.sqrt(Math.max(w, 0.0)),
							1.0e-3);
						double omegaEff = Math.max(omega + damping.dOmega(),
							1.0e-3);
						w2a = omegaEff * omegaEff;
					}
					if (w > (1.02 * sigma) * (1.02 * sigma)) {
						double e = Math.exp(-sigma * dt);
						double wd = Math.sqrt(Math.max(w2a - sigma * sigma,
							1.0e-9));
						double cos = Math.cos(wd * dt);
						double sin = Math.sin(wd * dt) / wd;
						a[index] = e * (cos + sigma * sin);
						b[index] = e * sin;
						d[index] = -e * w2a * sin;
						f[index] = e * (cos - sigma * sin);
						cp[index] = (1.0 - e * (cos + sigma * sin)) / w2a;
						cv[index] = (sigma - e * (sigma * cos
							+ (w2a - sigma * sigma) * sin)) / w2a;
					} else {
						a[index] = 1.0;
						f[index] = 1.0;
					}
					index++;
				}
			}
		}
		Vec3 listener = request.listener().eye().subtract(roomMin)
			.scale(scale);
		double[] psiR = new double[modes];
		index = 0;
		for (int kz = 0; kz < nz; kz++) {
			double mz = mode1(kz, lengthZ, listener.z);
			for (int ky = 0; ky < ny; ky++) {
				double my = mode1(ky, lengthY, listener.y);
				for (int kx = 0; kx < nx; kx++) {
					psiR[index++] = mode1(kx, lengthX, listener.x) * my * mz;
				}
			}
		}
		int frames = Math.max(1, (int) Math.round(
			request.lengthSeconds() * request.sampleRate()));
		float[] aF = new float[modes];
		float[] bF = new float[modes];
		float[] dF = new float[modes];
		float[] eF = new float[modes];
		float[] cpF = new float[modes];
		float[] cvF = new float[modes];
		float[] psiRF = new float[modes];
		for (int k = 0; k < modes; k++) {
			aF[k] = (float) a[k];
			bF[k] = (float) b[k];
			dF[k] = (float) d[k];
			eF[k] = (float) f[k];
			cpF[k] = (float) cp[k];
			cvF[k] = (float) cv[k];
			psiRF[k] = (float) psiR[k];
		}
		return new Prepared(roomMin.scale(-1.0), scale, lengthX, lengthY,
			lengthZ, nx, ny, nz, fc, request.sampleRate(), frames,
			a, b, d, f, cp, cv, psiR, aF, bF, dF, eF, cpF, cvF, psiRF,
			request.roomVersion(), request.speakerVersion());
	}

	private static double mode1(int k, double length, double x) {
		double norm = k == 0 ? Math.sqrt(1.0 / length)
			: Math.sqrt(2.0 / length);
		double clamped = Math.max(0.0, Math.min(length, x));
		return norm * Math.cos(Math.PI * k * clamped / length);
	}

	private static final class Prepared {
		private final Vec3 minNeg;
		private final double scale;
		private final double lengthX;
		private final double lengthY;
		private final double lengthZ;
		private final int nx;
		private final int ny;
		private final int nz;
		private final int modes;
		private final double fc;
		private final int sampleRate;
		private final int frames;
		private final double[] a;
		private final double[] b;
		private final double[] d;
		private final double[] f;
		private final double[] cp;
		private final double[] cv;
		private final double[] psiR;
		private final float[] aF;
		private final float[] bF;
		private final float[] dF;
		private final float[] eF;
		private final float[] cpF;
		private final float[] cvF;
		private final float[] psiRF;
		private final long roomVersion;
		private final long speakerVersion;

		private Prepared(Vec3 minNeg, double scale, double lengthX,
						 double lengthY, double lengthZ, int nx, int ny,
						 int nz, double fc, int sampleRate, int frames,
						 double[] a, double[] b, double[] d, double[] f,
						 double[] cp, double[] cv, double[] psiR,
						 float[] aF, float[] bF, float[] dF, float[] eF,
						 float[] cpF, float[] cvF, float[] psiRF,
						 long roomVersion,
						 long speakerVersion) {
			this.minNeg = minNeg;
			this.scale = scale;
			this.lengthX = lengthX;
			this.lengthY = lengthY;
			this.lengthZ = lengthZ;
			this.nx = nx;
			this.ny = ny;
			this.nz = nz;
			this.modes = nx * ny * nz;
			this.fc = fc;
			this.sampleRate = sampleRate;
			this.frames = frames;
			this.a = a;
			this.b = b;
			this.d = d;
			this.f = f;
			this.cp = cp;
			this.cv = cv;
			this.psiR = psiR;
			this.aF = aF;
			this.bF = bF;
			this.dF = dF;
			this.eF = eF;
			this.cpF = cpF;
			this.cvF = cvF;
			this.psiRF = psiRF;
			this.roomVersion = roomVersion;
			this.speakerVersion = speakerVersion;
		}

		private Vec3 local(Vec3 sourceBlocks) {
			return sourceBlocks.add(minNeg).scale(scale);
		}

		private float[] renderRaw(Vec3 source) {
			double[] forceP = new double[modes];
			double[] forceV = new double[modes];
			float[] forcePF = new float[modes];
			float[] forceVF = new float[modes];
			int index = 0;
			for (int kz = 0; kz < nz; kz++) {
				double mz = mode1(kz, lengthZ, source.z);
				for (int ky = 0; ky < ny; ky++) {
					double my = mode1(ky, lengthY, source.y);
					for (int kx = 0; kx < nx; kx++) {
						double ms = mode1(kx, lengthX, source.x) * my * mz;
						forceP[index] = cp[index] * ms;
						forceV[index] = cv[index] * ms;
						forcePF[index] = cpF[index] * (float) ms;
						forceVF[index] = cvF[index] * (float) ms;
						index++;
					}
				}
			}
			double tau = 1.0 / (2.0 * Math.PI * fc);
			double t0 = 4.0 * tau;
			double dt = 1.0 / sampleRate;
			int forceSteps = Math.max(4,
				(int) Math.ceil(12.0 * tau * sampleRate));
			float[] ir;
			if (modes <= ArdCudaSolver.MAX_MODES
				&& ArdCudaSolver.available()) {
				ir = ArdCudaSolver.render(new ArdCudaSolver.Input(aF, bF,
					dF, eF, forcePF, forceVF, psiRF, frames, forceSteps,
					dt, tau, t0));
			} else {
				double[] p = new double[modes];
				double[] v = new double[modes];
				double[] pn = new double[modes];
				double[] vn = new double[modes];
				ir = new float[frames];
				for (int n = 0; n < frames; n++) {
					double t = n * dt;
					double s = Math.exp(-0.5 * ((t - t0) / tau)
						* ((t - t0) / tau));
					double acc = 0.0;
					for (int k = 0; k < modes; k++) {
						double term = s * forceP[k];
						double termV = s * forceV[k];
						pn[k] = a[k] * p[k] + b[k] * v[k] + term;
						vn[k] = d[k] * p[k] + f[k] * v[k] + termV;
						acc += pn[k] * psiR[k];
					}
					double[] swapP = p;
					p = pn;
					pn = swapP;
					double[] swapV = v;
					v = vn;
					vn = swapV;
					ir[n] = (float) acc;
				}
			}
			return ir;
		}

		private SpatialRir toRir(float[] ir) {
			return new SpatialRir(sampleRate, 1, new float[][]{ir},
				0.0, frames / (double) sampleRate, roomVersion,
				speakerVersion, "ard:single-box");
		}
	}
}
