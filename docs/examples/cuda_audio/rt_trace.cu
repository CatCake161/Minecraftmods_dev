// Listener-centered voxel ray tracer for the late-reflection field.
//
// Compile offline with NVRTC (`GenRtPtx.java`) and embed the resulting PTX as
// `/assets/cinema/audio/rt_trace.ptx`. No CUDA Toolkit is required at runtime.
//
// Grid: one byte per block (0 = air, 1 = solid), one float reflection
// amplitude and one float scattering coefficient per block.
//
// Each pass traces a deterministic Fibonacci sphere from the listener. The
// affine `rayOffset` argument (advanced by the golden ratio on the host)
// rotates that sphere per pass so several passes can be accumulated without
// introducing an RNG. At every
// wall hit it performs next-event estimation: for each speaker that is on the
// front side of the wall and unoccluded, the diffuse lobe of that hit feeds the
// speaker's channel. Only the diffuse lobe is evaluated (the exact image solver
// owns the specular part), so the two never double count.
//
// Output per (ray, bounce):
//   delay  = travelled distance * metersPerBlock / speedOfSound
//   dir    = world-space listener -> first hit unit vector (VBAP input)
//   energy = accumulated diffuse amplitude at the hit (diagnostics)
//   chan   = 6 channel amplitudes from next-event estimation
//   chanDelay = 6 full path times (listener -> hit -> speaker)
//   hit    = world-space last reflection point
//   spk    = per-physical-speaker amplitudes from next-event estimation
//   spkDelay = per-speaker full path times (hit -> speaker included)
//   bands  = 6-band spectral tilt relative to the scalar path, from per-bounce
//            material reflection and ISO 9613-1 air absorption
//   edr    = channel x timeBin x band power, accumulated with atomics
//
// Next-event estimation runs on every bounce whose order (bounce + 1) is at
// least the `minOrder` argument, so production (minOrder = 3) feeds orders
// 3..bounces into the late field; orders 1-2 are owned by the exact image
// solver. Tests pass 1 or 2 to calibrate those orders against the exact
// enumeration. All amplitudes are scaled by sqrt(4*pi/rayCount): a ray stands
// for 4*pi/rayCount of solid angle, so the energy weight is 4*pi/rayCount and
// the binned power does not grow with the ray budget. `normMode` exists only so
// the calibration test can measure the level the normalization produces.

#define PI_F 3.14159265358979324f
#define AIR_EPS 1.0e-3f
// Octave-ish bands: 250, 500, 1k, 2k, 4k, 8k, 16k, 20k.
#define BAND_COUNT 8
// Amplitude normalization modes. Production is NORM_FOUR_PI_OVER_RAYS; the
// other two are measurement-only (RtLevelCalibrationTest).
#define NORM_FOUR_PI_OVER_RAYS 0
#define NORM_INV_RAYS 1
#define NORM_UNITY 2

__device__ __forceinline__ bool marchSolid(
	const unsigned char* __restrict__ solid,
	int sx, int sy, int sz,
	float px, float py, float pz,
	float dx, float dy, float dz,
	float maxDistance,
	float* outT, int* outCell, float* outNx, float* outNy, float* outNz)
{
	int ix = (int)floorf(px);
	int iy = (int)floorf(py);
	int iz = (int)floorf(pz);
	if (ix < 0 || iy < 0 || iz < 0 || ix >= sx || iy >= sy || iz >= sz) {
		return false;
	}
	int stepX = dx > 0.0f ? 1 : -1;
	int stepY = dy > 0.0f ? 1 : -1;
	int stepZ = dz > 0.0f ? 1 : -1;
	float tDeltaX = fabsf(dx) < 1.0e-9f ? 1.0e30f : fabsf(1.0f / dx);
	float tDeltaY = fabsf(dy) < 1.0e-9f ? 1.0e30f : fabsf(1.0f / dy);
	float tDeltaZ = fabsf(dz) < 1.0e-9f ? 1.0e30f : fabsf(1.0f / dz);
	float tMaxX = fabsf(dx) < 1.0e-9f ? 1.0e30f
		: ((dx > 0.0f ? (ix + 1.0f - px) : (px - ix)) / fabsf(dx));
	float tMaxY = fabsf(dy) < 1.0e-9f ? 1.0e30f
		: ((dy > 0.0f ? (iy + 1.0f - py) : (py - iy)) / fabsf(dy));
	float tMaxZ = fabsf(dz) < 1.0e-9f ? 1.0e30f
		: ((dz > 0.0f ? (iz + 1.0f - pz) : (pz - iz)) / fabsf(dz));
	for (int guard = 0; guard < 4096; guard++) {
		float t;
		if (tMaxX <= tMaxY && tMaxX <= tMaxZ) {
			ix += stepX;
			t = tMaxX;
			tMaxX += tDeltaX;
			*outNx = -(float)stepX;
			*outNy = 0.0f;
			*outNz = 0.0f;
		} else if (tMaxY <= tMaxZ) {
			iy += stepY;
			t = tMaxY;
			tMaxY += tDeltaY;
			*outNx = 0.0f;
			*outNy = -(float)stepY;
			*outNz = 0.0f;
		} else {
			iz += stepZ;
			t = tMaxZ;
			tMaxZ += tDeltaZ;
			*outNx = 0.0f;
			*outNy = 0.0f;
			*outNz = -(float)stepZ;
		}
		if (t > maxDistance) {
			return false;
		}
		if (ix < 0 || iy < 0 || iz < 0 || ix >= sx || iy >= sy || iz >= sz) {
			return false;
		}
		int index = (iz * sy + iy) * sx + ix;
		if (solid[index] != 0) {
			*outT = t;
			*outCell = index;
			return true;
		}
	}
	return false;
}

__device__ __forceinline__ bool segmentClear(
	const unsigned char* __restrict__ solid,
	int sx, int sy, int sz,
	float ox, float oy, float oz,
	float x0, float y0, float z0,
	float x1, float y1, float z1)
{
	// marchSolid walks local grid coordinates, but the next-event estimation
	// calls this with world-space endpoints. Convert both ends here so a grid
	// with a non-zero origin never tests a segment outside the voxel volume.
	x0 -= ox;
	y0 -= oy;
	z0 -= oz;
	x1 -= ox;
	y1 -= oy;
	z1 -= oz;
	float vx = x1 - x0;
	float vy = y1 - y0;
	float vz = z1 - z0;
	float distance = sqrtf(vx * vx + vy * vy + vz * vz);
	if (distance < 1.0e-4f) {
		return true;
	}
	float t;
	int cell;
	float nx;
	float ny;
	float nz;
	return !marchSolid(solid, sx, sy, sz, x0, y0, z0,
		vx / distance, vy / distance, vz / distance, distance - 1.0e-4f,
		&t, &cell, &nx, &ny, &nz);
}

extern "C" __global__ void rt_trace(
	const unsigned char* __restrict__ solid,
	const float* __restrict__ reflect,
	const float* __restrict__ scatter,
	const float* __restrict__ highBand,
	const int* __restrict__ materialId,
	int sx, int sy, int sz,
	float ox, float oy, float oz,
	float lx, float ly, float lz,
	const float* __restrict__ spPos,
	const int* __restrict__ spChan,
	const float* __restrict__ spGain,
	int spCount,
	int rayCount, int bounces, float maxDistance,
	// First reflection order next-event estimation may feed. Production passes
	// 3 so the exact image solver keeps orders 1-2.
	int minOrder,
	// Amplitude normalization selector, see NORM_* above.
	int normMode,
	// Per-pass decorrelation of the Fibonacci lattice (Cranley-Patterson):
	// the host advances it by the golden ratio every pass, so K accumulated
	// passes cover K times the directions without any RNG. 0 = base set.
	float rayOffset,
	float metersPerBlock, float speedOfSound,
	float* __restrict__ outDelay,
	float* __restrict__ outDir,
	float* __restrict__ outEnergy,
	float* __restrict__ outChan,
	float* __restrict__ outChanDelay,
	float* __restrict__ outHigh,
	int* __restrict__ outMaterial,
	// Per-material six-band reflection amplitude, matBandCount * 6 floats.
	// Cells without a valid material fall back to the scalar reflect[cell].
	const float* __restrict__ matBand,
	int matBandCount,
	// Per-band amplitude attenuation in nepers per metre (ISO 9613-1).
	const float* __restrict__ airAlpha,
	// Per (ray, bounce) six-band spectral tilt, relative to the broadband
	// path coefficient. 1.0 means "same as the scalar path".
	float* __restrict__ outBands,
	// Energy decay relief: channel x timeBin x band power. The host zeroes it
	// before the launch; every connected channel adds its band power with
	// atomics.
	float* __restrict__ outEdr,
	int edrBins,
	float edrBinSeconds,
	// Per-hit last reflection point in world space and the per-speaker NEE
	// result. Speaker identity is kept separate from the six 5.1 channels so
	// the host can place a tap on the exact physical speaker that received it.
	float* __restrict__ outHit,
	float* __restrict__ outSpk,
	float* __restrict__ outSpkDelay,
	int spOutStride)
{
	int i = blockIdx.x * blockDim.x + threadIdx.x;
	if (i >= rayCount) {
		return;
	}
	for (int b = 0; b < bounces; b++) {
		int out = i * bounces + b;
		outDelay[out] = 0.0f;
		outDir[out * 3 + 0] = 0.0f;
		outDir[out * 3 + 1] = 0.0f;
		outDir[out * 3 + 2] = 0.0f;
		outEnergy[out] = 0.0f;
		outHigh[out] = 0.0f;
		outMaterial[out] = -1;
		outHit[out * 3 + 0] = 0.0f;
		outHit[out * 3 + 1] = 0.0f;
		outHit[out * 3 + 2] = 0.0f;
		for (int s = 0; s < spOutStride; s++) {
			outSpk[out * spOutStride + s] = 0.0f;
			outSpkDelay[out * spOutStride + s] = 0.0f;
		}
		for (int c = 0; c < 6; c++) {
			outChan[out * 6 + c] = 0.0f;
			outChanDelay[out * 6 + c] = 0.0f;
		}
		for (int k = 0; k < BAND_COUNT; k++) {
			outBands[out * BAND_COUNT + k] = 0.0f;
		}
	}

	// Deterministic Fibonacci sphere: full-sphere coverage without RNG.
	// rayOffset rotates the spiral and shifts the z lattice by less than half
	// a step, so a single pass stays stratified and offset 0 reproduces the
	// original fixed set exactly. The phase is built with explicit rn
	// intrinsics so the compiler cannot contract it into an FMA: the CPU
	// reference in the tests must stay bit-comparable through the chaotic
	// diffuse bounces.
	float zShift = rayOffset - floorf(rayOffset);
	if (zShift >= 0.5f) {
		zShift -= 1.0f;
	}
	float z0 = 1.0f - 2.0f * (((float)i + 0.5f + zShift) / (float)rayCount);
	z0 = fminf(1.0f, fmaxf(-1.0f, z0));
	float r0 = sqrtf(fmaxf(0.0f, 1.0f - z0 * z0));
	float phi0 = __fadd_rn(
		__fmul_rn((float)i, 2.39996322972865332f),
		__fmul_rn(rayOffset, 6.2831853071795864f));
	float dx = cosf(phi0) * r0;
	float dy = sinf(phi0) * r0;
	float dz = z0;

	float px = lx - ox;
	float py = ly - oy;
	float pz = lz - oz;
	float travelled = 0.0f;
	float energy = 1.0f;
	float highSum = 0.0f;
	// Six-band amplitude transmission of the path so far. Every band follows
	// the same bounces as the scalar path but with its own material
	// reflection and air absorption; it never changes the traced direction.
	float bandEnergy[BAND_COUNT];
	#pragma unroll
	for (int k = 0; k < BAND_COUNT; k++) {
		bandEnergy[k] = 1.0f;
	}
	// Amplitude normalization: each ray stands for 4*pi/rayCount of solid
	// angle, so the energy weight is 4*pi/rayCount and the amplitude is
	// sqrt(4*pi/rayCount). Bins accumulate gain^2, so the binned power stays
	// independent of the ray count (up to sample variance). The other modes
	// exist only for the level calibration test.
	float ampNorm;
	if (normMode == NORM_INV_RAYS) {
		ampNorm = 1.0f / (float)rayCount;
	} else if (normMode == NORM_UNITY) {
		ampNorm = 1.0f;
	} else {
		ampNorm = sqrtf((4.0f * PI_F) / (float)rayCount);
	}
	// Arrival direction for VBAP is the listener -> current (last) reflection
	// point. Each bounce therefore pans from its own hit instead of the first
	// wall of the ray.
	float dDirX = 0.0f;
	float dDirY = 0.0f;
	float dDirZ = 0.0f;

	for (int b = 0; b < bounces; b++) {
		float hitT;
		int cell;
		float nx;
		float ny;
		float nz;
		if (!marchSolid(solid, sx, sy, sz, px, py, pz, dx, dy, dz,
			maxDistance, &hitT, &cell, &nx, &ny, &nz)) {
			break;
		}
		travelled += hitT;
		// Mixed specular/diffuse continuation. The path keeps the full
		// reflected amplitude; only the speaker NEE is scaled by the diffuse
		// lobe sqrt(scatter), so a low-scatter wall still carries specular
		// energy into later bounces instead of being forced fully diffuse.
		float scatterValue = fminf(1.0f, fmaxf(0.0f, scatter[cell]));
		energy *= reflect[cell];
		if (!isfinite(energy) || energy < 1.0e-5f) {
			break;
		}

		float hx = px + dx * hitT;
		float hy = py + dy * hitT;
		float hz = pz + dz * hitT;
		int out = i * bounces + b;
		outDelay[out] = travelled * metersPerBlock / speedOfSound;
		float wx = hx + ox - lx;
		float wy = hy + oy - ly;
		float wz = hz + oz - lz;
		float length = sqrtf(wx * wx + wy * wy + wz * wz);
		if (length < 1.0e-6f) {
			length = 1.0e-6f;
		}
		dDirX = wx / length;
		dDirY = wy / length;
		dDirZ = wz / length;
		outDir[out * 3 + 0] = dDirX;
		outDir[out * 3 + 1] = dDirY;
		outDir[out * 3 + 2] = dDirZ;
		outHit[out * 3 + 0] = hx + ox;
		outHit[out * 3 + 1] = hy + oy;
		outHit[out * 3 + 2] = hz + oz;
		outEnergy[out] = energy;
		// Average the high-band coefficient over the whole path: the exact
		// solver averages Tap.fromPath materials, not just the last hit.
		highSum += highBand[cell];
		outHigh[out] = highSum / (float)(b + 1);
		outMaterial[out] = materialId[cell];

		// Six-band path transmission. The scalar `energy` already applied
		// reflect[cell]; each band applies its own material coefficient plus
		// this segment's ISO 9613-1 air loss. The published value is the tilt
		// relative to the scalar path, so a consumer can multiply it in
		// without changing the broadband tap level.
		float segmentMeters = hitT * metersPerBlock;
		int bandMaterial = materialId[cell];
		float invEnergy = 1.0f / energy;
		#pragma unroll
		for (int k = 0; k < BAND_COUNT; k++) {
			float reflection = bandMaterial >= 0 && bandMaterial < matBandCount
				? matBand[bandMaterial * BAND_COUNT + k] : reflect[cell];
			bandEnergy[k] *= reflection
				* __expf(-airAlpha[k] * segmentMeters);
			outBands[out * BAND_COUNT + k] = bandEnergy[k] * invEnergy;
		}

		// Next-event estimation: only the diffuse lobe connects to a speaker.
		// The image solver owns the specular part. Every bounce with
		// order = b + 1 >= minOrder feeds the field.
		if (b + 1 >= minOrder) {
			float worldX = hx + ox;
			float worldY = hy + oy;
			float worldZ = hz + oz;
			float startX = worldX + nx * AIR_EPS;
			float startY = worldY + ny * AIR_EPS;
			float startZ = worldZ + nz * AIR_EPS;
			// Accumulate straight into the output slots. Register arrays would
			// be spilled to `.local` memory because the channel index is
			// dynamic; the slots are already zeroed above, and the same order
			// of additions keeps the CPU reference bit-comparable.
			for (int s = 0; s < spCount; s++) {
				float sxw = spPos[s * 3 + 0];
				float syw = spPos[s * 3 + 1];
				float szw = spPos[s * 3 + 2];
				float vx = sxw - worldX;
				float vy = syw - worldY;
				float vz = szw - worldZ;
				float dist2 = vx * vx + vy * vy + vz * vz;
				if (dist2 < 1.0e-6f) {
					continue;
				}
				float dist = sqrtf(dist2);
				float inv = 1.0f / dist;
				float cosIn = (vx * nx + vy * ny + vz * nz) * inv;
				if (cosIn <= 0.0f) {
					continue;
				}
				if (!segmentClear(solid, sx, sy, sz, ox, oy, oz,
					startX, startY, startZ, sxw, syw, szw)) {
					continue;
				}
				int channel = spChan[s];
				if (channel < 0 || channel >= 6) {
					continue;
				}
				// Lambertian BRDF (1/pi) * cos, and the same 1/max(1, m)
				// distance normalization the exact late taps use. Using 1/r^2
				// here made the tail tens of dB hotter than the image solver.
				// The full path includes the last segment hit -> speaker, so
				// the host can place the tap at the real propagation delay.
				float pathMeters = (travelled + dist) * metersPerBlock;
				float pathSeconds = pathMeters / speedOfSound;
				float weight = energy * sqrtf(scatterValue) * spGain[s] * cosIn
					/ (PI_F * fmaxf(1.0f, pathMeters)) * ampNorm;
				outChan[out * 6 + channel] += weight;
				outChanDelay[out * 6 + channel] += weight * pathSeconds;
				outSpk[out * spOutStride + s] += weight;
				outSpkDelay[out * spOutStride + s] += weight * pathSeconds;
			}
			// Convert the weighted delay sums into per-speaker mean delays,
			// then aggregate into the six 5.1 channel slots.
			for (int s = 0; s < spCount; s++) {
				float weight = outSpk[out * spOutStride + s];
				outSpkDelay[out * spOutStride + s] = weight > 0.0f
					? outSpkDelay[out * spOutStride + s] / weight : 0.0f;
			}
			// Convert the weighted delay sums into per-channel mean delays.
			for (int c = 0; c < 6; c++) {
				float weight = outChan[out * 6 + c];
				outChanDelay[out * 6 + c] = weight > 0.0f
					? outChanDelay[out * 6 + c] / weight : 0.0f;
			}
			// Energy decay relief. The band power is the channel amplitude
			// squared times the relative band gain squared; the host sums the
			// bins into a late-tail spectrum.
			if (edrBins > 0 && edrBinSeconds > 0.0f) {
				for (int c = 0; c < 6; c++) {
					float weight = outChan[out * 6 + c];
					if (weight <= 0.0f) {
						continue;
					}
					int edrBin = (int)(outChanDelay[out * 6 + c]
						/ edrBinSeconds);
					if (edrBin < 0 || edrBin >= edrBins) {
						continue;
					}
					float power = weight * weight;
					int base = (c * edrBins + edrBin) * BAND_COUNT;
					#pragma unroll
					for (int k = 0; k < BAND_COUNT; k++) {
						float band = outBands[out * BAND_COUNT + k];
						atomicAdd(&outEdr[base + k], power * band * band);
					}
				}
			}
		}

		// Mixed continuation: specular mirror for low-scatter materials,
		// cosine-weighted diffuse around the normal for high-scatter ones.
		// Keeping the mirror branch is what preserves parallel-wall flutter
		// echoes in the late field.
		float dot = dx * nx + dy * ny + dz * nz;
		float mirrorX = dx - 2.0f * dot * nx;
		float mirrorY = dy - 2.0f * dot * ny;
		float mirrorZ = dz - 2.0f * dot * nz;

		float tx;
		float ty;
		float tz;
		float ax = fabsf(nx);
		float ay = fabsf(ny);
		float az = fabsf(nz);
		if (ax <= ay && ax <= az) {
			tx = 0.0f;
			ty = -nz;
			tz = ny;
		} else if (ay <= az) {
			tx = nz;
			ty = 0.0f;
			tz = -nx;
		} else {
			tx = -ny;
			ty = nx;
			tz = 0.0f;
		}
		float tlen = sqrtf(tx * tx + ty * ty + tz * tz);
		if (tlen < 1.0e-6f) {
			tx = 1.0f;
			ty = 0.0f;
			tz = 0.0f;
			tlen = 1.0f;
		}
		tx /= tlen;
		ty /= tlen;
		tz /= tlen;
		float bx = ny * tz - nz * ty;
		float by = nz * tx - nx * tz;
		float bz = nx * ty - ny * tx;

		unsigned int h = (unsigned int)i * 747796405u
			+ (unsigned int)b * 2891336453u + 0x9E3779B9u;
		h ^= h >> 16; h *= 0x7feb352dU; h ^= h >> 15; h *= 0x846ca68bU;
		h ^= h >> 16;
		unsigned int h2 = h * 2246822519u;
		h2 ^= h2 >> 13; h2 *= 3266489917u; h2 ^= h2 >> 16;
		float u1 = (float)(h & 0x00ffffffu) / 16777215.0f;
		float u2 = (float)(h2 & 0x00ffffffu) / 16777215.0f;
		float rr = sqrtf(u1);
		float pp = 6.2831853071795864f * u2;
		float ox2 = rr * cosf(pp);
		float oy2 = rr * sinf(pp);
		float oz2 = sqrtf(fmaxf(0.0f, 1.0f - u1));

		float diffuseX = tx * ox2 + bx * oy2 + nx * oz2;
		float diffuseY = ty * ox2 + by * oy2 + ny * oz2;
		float diffuseZ = tz * ox2 + bz * oy2 + nz * oz2;
		dx = mirrorX * (1.0f - scatterValue) + diffuseX * scatterValue;
		dy = mirrorY * (1.0f - scatterValue) + diffuseY * scatterValue;
		dz = mirrorZ * (1.0f - scatterValue) + diffuseZ * scatterValue;
		float nlen = sqrtf(dx * dx + dy * dy + dz * dz);
		if (nlen < 1.0e-6f || nlen != nlen) {
			break;
		}
		dx /= nlen;
		dy /= nlen;
		dz /= nlen;

		px = hx + nx * AIR_EPS;
		py = hy + ny * AIR_EPS;
		pz = hz + nz * AIR_EPS;
	}
}
