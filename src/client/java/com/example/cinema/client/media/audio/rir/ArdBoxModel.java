package com.example.cinema.client.media.audio.rir;

import net.minecraft.world.phys.Vec3;

/**
 * One rectangular ARD subdomain in the multi-box solver.
 *
 * <p>Arrays use the GPU kernel's layout {@code (kx * ny + ky) * nz + kz}.
 * The basis for source/receiver projection is the physical cosine basis
 * {@code sqrt(2/L) cos(pi k x / L)}; the interface kernels use the matching
 * DCT grid basis on the shared solver grid.
 */
public final class ArdBoxModel {
	private static final double SOUND_SPEED = 343.0;

	private final int nx;
	private final int ny;
	private final int nz;
	private final double lengthX;
	private final double lengthY;
	private final double lengthZ;
	private final double dx;

	private final float[] a;
	private final float[] b;
	private final float[] d;
	private final float[] e;
	private final float[] forceP;
	private final float[] forceV;
	private final float[] psiR;

	private ArdBoxModel(int nx, int ny, int nz, double lengthX,
						 double lengthY, double lengthZ, double dx,
						 float[] a, float[] b, float[] d, float[] e,
						 float[] forceP, float[] forceV, float[] psiR) {
		this.nx = nx;
		this.ny = ny;
		this.nz = nz;
		this.lengthX = lengthX;
		this.lengthY = lengthY;
		this.lengthZ = lengthZ;
		this.dx = dx;
		this.a = a;
		this.b = b;
		this.d = d;
		this.e = e;
		this.forceP = forceP;
		this.forceV = forceV;
		this.psiR = psiR;
	}

	public static ArdBoxModel build(ArdBoxPlan plan, ArdBoxPlan.Box box,
									Vec3 source, Vec3 listener,
									double fcHz, int sampleRate,
									double t60, double ppw) {
		double blockMeters = plan.blockMeters();
		double lengthX = box.blocksX() * blockMeters;
		double lengthY = box.blocksY() * blockMeters;
		double lengthZ = box.blocksZ() * blockMeters;
		double dx = plan.dxMeters();
		int nx = Math.max(2, (int) Math.round(lengthX / dx));
		int ny = Math.max(2, (int) Math.round(lengthY / dx));
		int nz = Math.max(2, (int) Math.round(lengthZ / dx));
		int modes = nx * ny * nz;
		double[] w2 = new double[modes];
		double[] sigma = new double[modes];
		double[] w2a = new double[modes];
		double[] a = new double[modes];
		double[] b = new double[modes];
		double[] d = new double[modes];
		double[] e = new double[modes];
		double[] cp = new double[modes];
		double[] cv = new double[modes];
		double[] psiS = new double[modes];
		double[] psiR = new double[modes];
		double[] sx = basis(nx, lengthX, source == null ? 0.0 : source.x);
		double[] sy = basis(ny, lengthY, source == null ? 0.0 : source.y);
		double[] sz = basis(nz, lengthZ, source == null ? 0.0 : source.z);
		double[] rx = basis(nx, lengthX, listener == null ? 0.0 : listener.x);
		double[] ry = basis(ny, lengthY, listener == null ? 0.0 : listener.y);
		double[] rz = basis(nz, lengthZ, listener == null ? 0.0 : listener.z);
		double uniformSigma = Math.log(1000.0) / Math.max(0.05, t60);
		ArdImpedanceModel.WallModel impedance =
			ArdImpedanceModel.forBox(box.walls(), lengthX, lengthY, lengthZ);
		double dt = 1.0 / sampleRate;
		int index = 0;
		for (int kx = 0; kx < nx; kx++) {
			double cx = Math.PI * kx / lengthX;
			for (int ky = 0; ky < ny; ky++) {
				double cy = Math.PI * ky / lengthY;
				for (int kz = 0; kz < nz; kz++) {
					double cz = Math.PI * kz / lengthZ;
					double w = SOUND_SPEED * SOUND_SPEED
						* (cx * cx + cy * cy + cz * cz);
					double s = uniformSigma;
					double wa = w;
					if (impedance != null) {
						ArdImpedanceModel.Damping damping = impedance.damping(
							w, kx, ky, kz);
						s = damping.sigma();
						double omega = Math.max(Math.sqrt(Math.max(w, 0.0)),
							1.0e-3);
						double omegaEff = Math.max(omega + damping.dOmega(),
							1.0e-3);
						wa = omegaEff * omegaEff;
					}
					w2[index] = w;
					sigma[index] = s;
					w2a[index] = wa;
					boolean active = w > (1.02 * s) * (1.02 * s);
					if (active) {
						double decay = Math.exp(-s * dt);
						double wd = Math.sqrt(Math.max(wa - s * s, 1.0e-9));
						double cos = Math.cos(wd * dt);
						double sin = Math.sin(wd * dt) / wd;
						a[index] = decay * (cos + s * sin);
						b[index] = decay * sin;
						d[index] = -decay * wa * sin;
						e[index] = decay * (cos - s * sin);
						cp[index] = (1.0 - decay * (cos + s * sin)) / wa;
						cv[index] = (s - decay * (s * cos
							+ (wa - s * s) * sin)) / wa;
					} else {
						a[index] = 1.0;
						e[index] = 1.0;
					}
					psiS[index] = sx[kx] * sy[ky] * sz[kz];
					psiR[index] = rx[kx] * ry[ky] * rz[kz];
					index++;
				}
			}
		}
		// Replace the physical basis with the GPU layout after computing it.
		float[] aF = new float[modes];
		float[] bF = new float[modes];
		float[] dF = new float[modes];
		float[] eF = new float[modes];
		float[] fpF = new float[modes];
		float[] fvF = new float[modes];
		float[] psiF = new float[modes];
		for (int i = 0; i < modes; i++) {
			aF[i] = (float) a[i];
			bF[i] = (float) b[i];
			dF[i] = (float) d[i];
			eF[i] = (float) e[i];
			fpF[i] = (float) (cp[i] * psiS[i]);
			fvF[i] = (float) (cv[i] * psiS[i]);
			psiF[i] = (float) psiR[i];
		}
		return new ArdBoxModel(nx, ny, nz, lengthX, lengthY, lengthZ,
			blockMeters / plan.subCells(), aF, bF, dF, eF, fpF, fvF, psiF);
	}

	private static double[] basis(int n, double length, double x) {
		double[] values = new double[n];
		double clamped = Math.max(0.0, Math.min(length, x));
		for (int k = 0; k < n; k++) {
			values[k] = (k == 0 ? Math.sqrt(1.0 / length)
				: Math.sqrt(2.0 / length))
				* Math.cos(Math.PI * k * clamped / length);
		}
		return values;
	}

	public int nx() {
		return nx;
	}

	public int ny() {
		return ny;
	}

	public int nz() {
		return nz;
	}

	public int modes() {
		return nx * ny * nz;
	}

	public double lengthX() {
		return lengthX;
	}

	public double lengthY() {
		return lengthY;
	}

	public double lengthZ() {
		return lengthZ;
	}

	public double dx() {
		return dx;
	}

	public float[] a() {
		return a;
	}

	public float[] b() {
		return b;
	}

	public float[] d() {
		return d;
	}

	public float[] e() {
		return e;
	}

	public float[] forceP() {
		return forceP;
	}

	public float[] forceV() {
		return forceV;
	}

	public float[] psiR() {
		return psiR;
	}
}
