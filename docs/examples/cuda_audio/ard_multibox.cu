// Two-box ARD interface kernels.
//
// Each box keeps its DCT-II modal state.  The interface needs the pressure on
// six x-slices next to the split (three interior + three ghost from the
// neighbour).  The transforms are separable (DCT-II in x, y, z), so one block
// evaluates the six slices from the modal array with shared-memory stages.
//
//   eval6   : modes -> 6 x-slices
//   residual: 6th-order ghost-cell Laplacian mismatch -> 3 force slices
//   project : 3 force slices -> modal v += dt * f
//
// Build with CUDA 13.4 (driver 617.42 supports PTX 9.4):
//   nvcc -ptx -arch=sm_120 -I <cuda_crt>/include -o ard_multibox.ptx ard_multibox.cu

__constant__ float C2[7] = {
	2.0f / 180.0f, -27.0f / 180.0f, 270.0f / 180.0f, -490.0f / 180.0f,
	270.0f / 180.0f, -27.0f / 180.0f, 2.0f / 180.0f
};

extern "C" __global__ void eval6(
	const float* __restrict__ q,
	const float* __restrict__ px,
	const float* __restrict__ py,
	const float* __restrict__ pz,
	float* __restrict__ out,
	int nx, int ny, int nz,
	int y0, int z0, int ny_sub, int nz_sub) {
	extern __shared__ float shared[];
	int size = 6 * ny * nz;
	float* s1 = shared;
	float* s2 = shared + size;
	int total = size;
	for (int idx = threadIdx.x; idx < total; idx += blockDim.x) {
		int i = idx / (ny * nz);
		int rem = idx % (ny * nz);
		int ky = rem / nz;
		int kz = rem % nz;
		float acc = 0.0f;
		for (int kx = 0; kx < nx; kx++) {
			acc += q[(kx * ny + ky) * nz + kz] * px[i * nx + kx];
		}
		s1[idx] = acc;
	}
	__syncthreads();
	for (int idx = threadIdx.x; idx < total; idx += blockDim.x) {
		int i = idx / (ny * nz);
		int rem = idx % (ny * nz);
		int y = rem / nz;
		int kz = rem % nz;
		float acc = 0.0f;
		for (int ky = 0; ky < ny; ky++) {
			acc += s1[(i * ny + ky) * nz + kz] * py[y * ny + ky];
		}
		s2[idx] = acc;
	}
	__syncthreads();
	int total_sub = 6 * ny_sub * nz_sub;
	for (int idx = threadIdx.x; idx < total_sub; idx += blockDim.x) {
		int i = idx / (ny_sub * nz_sub);
		int rem = idx % (ny_sub * nz_sub);
		int ys = rem / nz_sub;
		int zs = rem % nz_sub;
		int y = y0 + ys;
		int z = z0 + zs;
		float acc = 0.0f;
		for (int kz = 0; kz < nz; kz++) {
			acc += s2[(i * ny + y) * nz + kz] * pz[z * nz + kz];
		}
		out[(i * ny_sub + ys) * nz_sub + zs] = acc;
	}
}

extern "C" __global__ void project(
	const float* __restrict__ f,     // 3 * ny * nz
	const float* __restrict__ px,    // 6 * nx
	const float* __restrict__ py,
	const float* __restrict__ pz,
	float* __restrict__ v,           // nx * ny * nz
	float dt, int xrow, int nx, int ny, int nz,
	int y0, int z0, int ny_sub, int nz_sub) {
	extern __shared__ float shared[];
	int size = 3 * ny * nz;
	float* s1 = shared;
	float* s2 = shared + size;
	int total3 = size;
	for (int idx = threadIdx.x; idx < total3; idx += blockDim.x) {
		int i = idx / (ny * nz);
		int rem = idx % (ny * nz);
		int y = rem / nz;
		int kz = rem % nz;
		float acc = 0.0f;
		if (y >= y0 && y < y0 + ny_sub) {
			for (int zs = 0; zs < nz_sub; zs++) {
				acc += f[(i * ny_sub + (y - y0)) * nz_sub + zs]
					* pz[(z0 + zs) * nz + kz];
			}
		}
		s1[idx] = acc;
	}
	__syncthreads();
	for (int idx = threadIdx.x; idx < total3; idx += blockDim.x) {
		int i = idx / (ny * nz);
		int rem = idx % (ny * nz);
		int ky = rem / nz;
		int kz = rem % nz;
		float acc = 0.0f;
		for (int y = 0; y < ny; y++) {
			acc += s1[(i * ny + y) * nz + kz] * py[y * ny + ky];
		}
		s2[idx] = acc;
	}
	__syncthreads();
	int total = nx * ny * nz;
	for (int idx = threadIdx.x; idx < total; idx += blockDim.x) {
		int kx = idx / (ny * nz);
		int rem = idx % (ny * nz);
		int ky = rem / nz;
		int kz = rem % nz;
		float acc = 0.0f;
		for (int i = 0; i < 3; i++) {
			acc += s2[(i * ny + ky) * nz + kz] * px[(xrow + i) * nx + kx];
		}
		v[idx] += dt * acc;
	}
}

extern "C" __global__ void residual(
	const float* __restrict__ a6,
	const float* __restrict__ b6,
	float* __restrict__ fa3,
	float* __restrict__ fb3,
	float c, float dx, int nx, int ny_sub, int nz_sub) {
	int total = ny_sub * nz_sub;
	for (int idx = threadIdx.x; idx < total; idx += blockDim.x) {
		int y = idx / nz_sub;
		int z = idx % nz_sub;
		// six A slices are a6[0..5] = A[nx-6..nx-1]
		for (int s = 0; s < 3; s++) {
			float t[7], r[7];
			for (int m = 0; m < 7; m++) {
				int k = (3 + s) - 3 + m;  // A index relative to the 6-slice window
				if (k <= 5) {
					t[m] = a6[(k * ny_sub + y) * nz_sub + z];
					r[m] = t[m];
				} else {
					int g = k - 6;  // B index 0,1,2
					t[m] = b6[(g * ny_sub + y) * nz_sub + z];
					int mirror = 11 - k;  // 2*nx-1-abs -> in the 6 window
					r[m] = a6[(mirror * ny_sub + y) * nz_sub + z];
				}
			}
			float dt2 = 0.0f, dr2 = 0.0f;
			for (int m = 0; m < 7; m++) {
				dt2 += C2[m] * t[m];
				dr2 += C2[m] * r[m];
			}
			fa3[(s * ny_sub + y) * nz_sub + z] =
				c * c * (dt2 - dr2) / (dx * dx);
		}
		for (int s = 0; s < 3; s++) {
			float t[7], r[7];
			for (int m = 0; m < 7; m++) {
				int k = s - 3 + m;  // B index relative to B[0]
				if (k >= 0) {
					t[m] = b6[(k * ny_sub + y) * nz_sub + z];
					r[m] = t[m];
				} else {
					t[m] = a6[(6 + k) * ny_sub * nz_sub + y * nz_sub + z];
					int mirror = -k - 1;
					r[m] = b6[(mirror * ny_sub + y) * nz_sub + z];
				}
			}
			float dt2 = 0.0f, dr2 = 0.0f;
			for (int m = 0; m < 7; m++) {
				dt2 += C2[m] * t[m];
				dr2 += C2[m] * r[m];
			}
			fb3[(s * ny_sub + y) * nz_sub + z] =
				c * c * (dt2 - dr2) / (dx * dx);
		}
	}
}


extern "C" __global__ void eval6Y(
	const float* __restrict__ q,
	const float* __restrict__ py6,
	const float* __restrict__ px,
	const float* __restrict__ pz,
	float* __restrict__ out,
	int nx, int ny, int nz,
	int x0, int z0, int nxs, int nzs) {
	extern __shared__ float sh[];
	int size = 6 * nx * nz;
	float* s1 = sh;
	float* s2 = sh + size;
	for (int idx = threadIdx.x; idx < size; idx += blockDim.x) {
		int i = idx / (nx * nz);
		int rem = idx % (nx * nz);
		int kx = rem / nz;
		int kz = rem % nz;
		float acc = 0.0f;
		for (int ky = 0; ky < ny; ky++) {
			acc += q[(kx * ny + ky) * nz + kz] * py6[i * ny + ky];
		}
		s1[idx] = acc;
	}
	__syncthreads();
	for (int idx = threadIdx.x; idx < size; idx += blockDim.x) {
		int i = idx / (nx * nz);
		int rem = idx % (nx * nz);
		int x = rem / nz;
		int kz = rem % nz;
		float acc = 0.0f;
		for (int kx = 0; kx < nx; kx++) {
			acc += s1[(i * nx + kx) * nz + kz] * px[x * nx + kx];
		}
		s2[idx] = acc;
	}
	__syncthreads();
	int total = 6 * nxs * nzs;
	for (int idx = threadIdx.x; idx < total; idx += blockDim.x) {
		int i = idx / (nxs * nzs);
		int rem = idx % (nxs * nzs);
		int xs = rem / nzs;
		int zs = rem % nzs;
		int x = x0 + xs;
		int z = z0 + zs;
		float acc = 0.0f;
		for (int kz = 0; kz < nz; kz++) {
			acc += s2[(i * nx + x) * nz + kz] * pz[z * nz + kz];
		}
		out[(i * nxs + xs) * nzs + zs] = acc;
	}
}

extern "C" __global__ void projectY(
	const float* __restrict__ f,
	const float* __restrict__ py6,
	const float* __restrict__ px,
	const float* __restrict__ pz,
	float* __restrict__ v,
	float dt, int xrow, int nx, int ny, int nz,
	int x0, int z0, int nxs, int nzs) {
	extern __shared__ float shared[];
	int size = 3 * nx * nz;
	float* s1 = shared;
	float* s2 = shared + size;
	for (int idx = threadIdx.x; idx < size; idx += blockDim.x) {
		int i = idx / (nx * nz);
		int rem = idx % (nx * nz);
		int x = rem / nz;
		int kz = rem % nz;
		float acc = 0.0f;
		if (x >= x0 && x < x0 + nxs) {
			for (int zs = 0; zs < nzs; zs++) {
				acc += f[(i * nxs + (x - x0)) * nzs + zs]
					* pz[(z0 + zs) * nz + kz];
			}
		}
		s1[idx] = acc;
	}
	__syncthreads();
	for (int idx = threadIdx.x; idx < size; idx += blockDim.x) {
		int i = idx / (nx * nz);
		int rem = idx % (nx * nz);
		int kx = rem / nz;
		int kz = rem % nz;
		float acc = 0.0f;
		for (int x = 0; x < nx; x++) {
			acc += s1[(i * nx + x) * nz + kz] * px[x * nx + kx];
		}
		s2[idx] = acc;
	}
	__syncthreads();
	int total = nx * ny * nz;
	for (int idx = threadIdx.x; idx < total; idx += blockDim.x) {
		int kx = idx / (ny * nz);
		int rem = idx % (ny * nz);
		int ky = rem / nz;
		int kz = rem % nz;
		float acc = 0.0f;
		for (int i = 0; i < 3; i++) {
			acc += s2[(i * nx + kx) * nz + kz] * py6[(xrow + i) * ny + ky];
		}
		v[idx] += dt * acc;
	}
}


extern "C" __global__ void eval6Z(
	const float* __restrict__ q,
	const float* __restrict__ pz6,
	const float* __restrict__ px,
	const float* __restrict__ py,
	float* __restrict__ out,
	int nx, int ny, int nz,
	int x0, int y0, int nxs, int nys) {
	extern __shared__ float sh[];
	int size = 6 * nx * ny;
	float* s1 = sh;
	float* s2 = sh + size;
	for (int idx = threadIdx.x; idx < size; idx += blockDim.x) {
		int i = idx / (nx * ny);
		int rem = idx % (nx * ny);
		int kx = rem / ny;
		int ky = rem % ny;
		float acc = 0.0f;
		for (int kz = 0; kz < nz; kz++) {
			acc += q[(kx * ny + ky) * nz + kz] * pz6[i * nz + kz];
		}
		s1[idx] = acc;
	}
	__syncthreads();
	for (int idx = threadIdx.x; idx < size; idx += blockDim.x) {
		int i = idx / (nx * ny);
		int rem = idx % (nx * ny);
		int x = rem / ny;
		int ky = rem % ny;
		float acc = 0.0f;
		for (int kx = 0; kx < nx; kx++) {
			acc += s1[(i * nx + kx) * ny + ky] * px[x * nx + kx];
		}
		s2[idx] = acc;
	}
	__syncthreads();
	int total = 6 * nxs * nys;
	for (int idx = threadIdx.x; idx < total; idx += blockDim.x) {
		int i = idx / (nxs * nys);
		int rem = idx % (nxs * nys);
		int xs = rem / nys;
		int ys = rem % nys;
		int x = x0 + xs;
		int y = y0 + ys;
		float acc = 0.0f;
		for (int ky = 0; ky < ny; ky++) {
			acc += s2[(i * nx + x) * ny + ky] * py[y * ny + ky];
		}
		out[(i * nxs + xs) * nys + ys] = acc;
	}
}

extern "C" __global__ void projectZ(
	const float* __restrict__ f,
	const float* __restrict__ pz6,
	const float* __restrict__ px,
	const float* __restrict__ py,
	float* __restrict__ v,
	float dt, int xrow, int nx, int ny, int nz,
	int x0, int y0, int nxs, int nys) {
	extern __shared__ float shared[];
	int size = 3 * nx * ny;
	float* s1 = shared;
	float* s2 = shared + size;
	for (int idx = threadIdx.x; idx < size; idx += blockDim.x) {
		int i = idx / (nx * ny);
		int rem = idx % (nx * ny);
		int x = rem / ny;
		int ky = rem % ny;
		float acc = 0.0f;
		if (x >= x0 && x < x0 + nxs) {
			for (int ys = 0; ys < nys; ys++) {
				acc += f[(i * nxs + (x - x0)) * nys + ys]
					* py[(y0 + ys) * ny + ky];
			}
		}
		s1[idx] = acc;
	}
	__syncthreads();
	for (int idx = threadIdx.x; idx < size; idx += blockDim.x) {
		int i = idx / (nx * ny);
		int rem = idx % (nx * ny);
		int kx = rem / ny;
		int ky = rem % ny;
		float acc = 0.0f;
		for (int x = 0; x < nx; x++) {
			acc += s1[(i * nx + x) * ny + ky] * px[x * nx + kx];
		}
		s2[idx] = acc;
	}
	__syncthreads();
	int total = nx * ny * nz;
	for (int idx = threadIdx.x; idx < total; idx += blockDim.x) {
		int kx = idx / (ny * nz);
		int rem = idx % (ny * nz);
		int ky = rem / nz;
		int kz = rem % nz;
		float acc = 0.0f;
		for (int i = 0; i < 3; i++) {
			acc += s2[(i * nx + kx) * ny + ky] * pz6[(xrow + i) * nz + kz];
		}
		v[idx] += dt * acc;
	}
}
