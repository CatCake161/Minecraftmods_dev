// Single-box Adaptive Rectangular Decomposition (ARD) modal step.
//
// State per mode: pressure coefficient p and its time derivative v.
// The update is the exact matrix exponential of the damped oscillator
//   p'' + 2*sigma*p' + omega^2*p = s(t) * force
// with constant coefficients over one time step:
//   a = e^(-sigma dt) * (cos(wd dt) + (sigma/wd) sin(wd dt))
//   b = e^(-sigma dt) * sin(wd dt) / wd
//   d = -e^(-sigma dt) * omega^2 * sin(wd dt) / wd
//   e = e^(-sigma dt) * (cos(wd dt) - (sigma/wd) sin(wd dt))
// The force coefficients live in fp/fv, so the kernel only multiplies by s(t).
//
// One thread walks several modes (grid-stride). The receiver pressure is the
// dot product p . psi, reduced per block and atomically added to out[step].
// The caller points `out` at the current sample, so no step index is needed.
//
// Build (portable sm_75 PTX target; verified with NVRTC 12.8):
//   nvcc -ptx -arch=compute_75 -o ard_step.ptx ard_step.cu

extern "C" __global__ void ardStep(
	float* __restrict__ p,
	float* __restrict__ v,
	const float* __restrict__ a,
	const float* __restrict__ b,
	const float* __restrict__ d,
	const float* __restrict__ e,
	const float* __restrict__ fp,
	const float* __restrict__ fv,
	const float* __restrict__ psi,
	float s,
	int hasForce,
	float* __restrict__ out,
	int n) {
	__shared__ float cache[256];
	int tid = threadIdx.x;
	float acc = 0.0f;
	int stride = blockDim.x * gridDim.x;
	for (int i = blockIdx.x * blockDim.x + tid; i < n; i += stride) {
		float pn;
		float vn;
		if (hasForce) {
			pn = fmaf(a[i], p[i], fmaf(b[i], v[i], s * fp[i]));
			vn = fmaf(d[i], p[i], fmaf(e[i], v[i], s * fv[i]));
		} else {
			pn = fmaf(a[i], p[i], b[i] * v[i]);
			vn = fmaf(d[i], p[i], e[i] * v[i]);
		}
		p[i] = pn;
		v[i] = vn;
		acc = fmaf(pn, psi[i], acc);
	}
	cache[tid] = acc;
	__syncthreads();
	for (int offset = blockDim.x >> 1; offset > 0; offset >>= 1) {
		if (tid < offset) {
			cache[tid] += cache[tid + offset];
		}
		__syncthreads();
	}
	if (tid == 0) {
		atomicAdd(out, cache[0]);
	}
}
