// Time-chunked single-box Adaptive Rectangular Decomposition (ARD) kernel.
//
// State per mode: pressure coefficient p and its time derivative v.
// The update is the exact matrix exponential of the damped oscillator
//   p'' + 2*sigma*p' + omega^2*p = s(t) * force
// with constant coefficients over one time step:
//   a = e^(-sigma dt) * (cos(wd dt) + (sigma/wd) sin(wd dt))
//   b = e^(-sigma dt) * sin(wd dt) / wd
//   d = -e^(-sigma dt) * omega^2 * sin(wd dt) / wd
//   e = e^(-sigma dt) * (cos(wd dt) - (sigma/wd) sin(wd dt))
//
// One thread owns one mode for the whole chunk. p/v and the seven coefficient
// arrays stay in registers; only p/v are loaded at the chunk start and stored
// at the chunk end. One block-wide reduction per step produces the receiver
// dot product p . psi and atomically accumulates it into out[step].
//
// The host must launch at most 1024 blocks of 256 threads (262144 modes).
//
// Build (portable sm_75 PTX target; verified with NVRTC 12.8):
//   nvcc -ptx -arch=compute_75 -o ard_chunk.ptx ard_chunk.cu

extern "C" __global__ void ardStepChunk(
	float* __restrict__ pState,
	float* __restrict__ vState,
	const float* __restrict__ a,
	const float* __restrict__ b,
	const float* __restrict__ d,
	const float* __restrict__ e,
	const float* __restrict__ fp,
	const float* __restrict__ fv,
	const float* __restrict__ psi,
	float* __restrict__ out,
	int n,
	float dt,
	float tau,
	float t0,
	int forceSteps,
	int startStep,
	int chunkSteps) {
	// 256 threads = 8 warps.
	__shared__ float warpSums[8];
	__shared__ float sourceShared;
	__shared__ int forceShared;
	int tid = threadIdx.x;
	int warp = tid >> 5;
	int index = blockIdx.x * blockDim.x + tid;
	bool active = index < n;

	// Coefficients and state are invariant over the chunk. Keep them in
	// registers instead of re-reading nine global arrays every time step.
	float ai = active ? a[index] : 0.0f;
	float bi = active ? b[index] : 0.0f;
	float di = active ? d[index] : 0.0f;
	float ei = active ? e[index] : 0.0f;
	float fpi = active ? fp[index] : 0.0f;
	float fvi = active ? fv[index] : 0.0f;
	float psii = active ? psi[index] : 0.0f;
	float p = active ? pState[index] : 0.0f;
	float v = active ? vState[index] : 0.0f;

	for (int local = 0; local < chunkSteps; local++) {
		int step = startStep + local;
		if (tid == 0) {
			int force = step < forceSteps;
			forceShared = force;
			if (force) {
				float time = (float) step * dt;
				float x = (time - t0) / tau;
				sourceShared = expf(-0.5f * x * x);
			} else {
				sourceShared = 0.0f;
			}
		}
		__syncthreads();
		float s = sourceShared;
		int hasForce = forceShared;

		float pn;
		float vn;
		if (hasForce) {
			pn = fmaf(ai, p, fmaf(bi, v, s * fpi));
			vn = fmaf(di, p, fmaf(ei, v, s * fvi));
		} else {
			pn = fmaf(ai, p, bi * v);
			vn = fmaf(di, p, ei * v);
		}
		p = pn;
		v = vn;
		float acc = active ? pn * psii : 0.0f;

		// Warp reduction, then one small shared-memory reduction across the
		// eight warps. This is much cheaper than a shared-memory tree with a
		// barrier per level (the previous one-step kernel).
		#pragma unroll
		for (int offset = 16; offset > 0; offset >>= 1) {
			acc += __shfl_down_sync(0xffffffff, acc, offset);
		}
		if ((tid & 31) == 0) {
			warpSums[warp] = acc;
		}
		__syncthreads();
		if (tid == 0) {
			float sum = 0.0f;
			#pragma unroll
			for (int i = 0; i < 8; i++) {
				sum += warpSums[i];
			}
			atomicAdd(out + step, sum);
		}
		// Keep thread 0's read of warpSums/atomicAdd ahead of the next step's
		// warp writes and sourceShared update.
		__syncthreads();
	}
	if (active) {
		pState[index] = p;
		vState[index] = v;
	}
}
