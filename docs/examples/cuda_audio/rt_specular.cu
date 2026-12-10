// Higher-order specular image-source solver for the late field.
//
// Compile offline with NVRTC (`GenRtPtx.java`) and embed the resulting PTX as
// `/assets/cinema/audio/rt_specular.ptx`. No CUDA Toolkit is required at
// runtime.
//
// This kernel is the GPU port of `ImageSourcePathSolver` for orders 2..4. The
// host enumerates plane sequences (no consecutive equal plane) and uploads one
// row per sequence; one thread owns one sequence and evaluates it for every
// speaker. For each (sequence, speaker) pair it
//
//   1. mirrors the speaker through the plane chain, rejecting a plane when the
//      current image or the listener is not strictly on its interior side,
//   2. prunes on the gain upper bound (the per-bounce specular pressure
//      product, a true upper bound because the distance rule only divides),
//   3. prunes on the delay upper bound: the final image-to-listener distance
//      is exactly the path length, so the delay can be rejected before any
//      reflection point is reconstructed,
//   4. backtracks the reflection points and validates the plane u/v bounds
//      (same 0.10 margin as the CPU solver),
//   5. tests every leg source -> p0 -> ... -> pN -> listener with a voxel DDA
//      in grid-local coordinates (same `segmentClear` as rt_trace.cu),
//   6. emits delay = (pathMeters - directMeters) / c + directDelay and
//      gain = product(sqrt((1 - alpha) * (1 - scattering))) * speakerGain
//              / max(1, pathMeters).
//
// The gain formula is exactly the specular split of the CPU solver
// (`AcousticScattering.specularPressure`), so the two can be compared tap for
// tap. Occluded paths are dropped instead of attenuated; the late bus owns the
// attenuated tail.
//
// Plane layout is axis aligned: n is one of the six axis normals and d is the
// plane offset in block coordinates (n . x = d). u/v are the tangential axes
// that match `MirrorPlane.contains`: X -> (y, z), Y -> (x, z), Z -> (x, y).
//
// Output is a compacted tap list. Slots are reserved with a single atomic
// counter; the host points each tap back at its sequence index, so it can
// rebuild the CPU path key and sort the (nondeterministic) append order.
//
// Pruning summary:
//   * sequence cap: enforced on the host while the catalog is built,
//   * image/listener half-space rejection at every bounce,
//   * gain upper bound midway through the chain,
//   * distance-derived delay window (1 ms .. maxDelaySeconds),
//   * plane u/v bounds with the CPU's 0.10 block margin,
//   * per-leg voxel visibility.

#define PATH_EPS 1.0e-6f
#define BOUNDS_MARGIN 0.10f
#define MIN_DELAY_SECONDS 0.001f
#define SEQ_STRIDE 4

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

__device__ __forceinline__ bool segmentClearLocal(
	const unsigned char* __restrict__ solid,
	int sx, int sy, int sz,
	float x0, float y0, float z0,
	float x1, float y1, float z1)
{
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

// Kernel parameters grouped so the template helpers stay readable. Every field
// is a pointer or a scalar, so the compiler keeps the group in registers.
struct SpecularScene {
	const float* planeN;
	const float* planeD;
	const float* planeMinU;
	const float* planeMaxU;
	const float* planeMinV;
	const float* planeMaxV;
	const int* planeMat;
	const float* matAlpha;
	const float* matSigma;
	int matCount;
	const unsigned char* solid;
	int sx;
	int sy;
	int sz;
	float ox;
	float oy;
	float oz;
	float lx;
	float ly;
	float lz;
	const float* spPos;
	const int* spChan;
	const float* spGain;
	const int* seqPlanes;
	float maxDelaySeconds;
	float minGain;
	float directDelay;
	float metersPerBlock;
	float speedOfSound;
	float* outDelay;
	float* outGain;
	float* outDir;
	int* outOrder;
	int* outChannel;
	int* outSpeaker;
	int* outSeq;
	// World-space first reflection point (speaker -> room), used for the
	// physical speaker's directivity at the emitting surface.
	float* outPoint;
	int* outCount;
	int capacity;
};

__device__ __forceinline__ float signedDistance(const SpecularScene& sc, int p,
											   float x, float y, float z)
{
	return sc.planeN[p * 3] * x + sc.planeN[p * 3 + 1] * y
		+ sc.planeN[p * 3 + 2] * z - sc.planeD[p];
}

// Rejects a bounce whose current image or the listener is not on the interior
// side, then mirrors the image. Matches ImageSourcePathSolver's EPSILON check.
__device__ __forceinline__ bool mirrorAndCheck(const SpecularScene& sc, int p,
											   float x, float y, float z,
											   float* outX, float* outY,
											   float* outZ)
{
	const float nx = sc.planeN[p * 3];
	const float ny = sc.planeN[p * 3 + 1];
	const float nz = sc.planeN[p * 3 + 2];
	const float d = nx * x + ny * y + nz * z - sc.planeD[p];
	const float dl = nx * sc.lx + ny * sc.ly + nz * sc.lz - sc.planeD[p];
	if (d <= PATH_EPS || dl <= PATH_EPS) {
		return false;
	}
	*outX = x - 2.0f * d * nx;
	*outY = y - 2.0f * d * ny;
	*outZ = z - 2.0f * d * nz;
	return true;
}

// Per-bounce specular pressure: sqrt((1 - alpha) * (1 - scattering)).
__device__ __forceinline__ float planePressure(const SpecularScene& sc, int p)
{
	const int material = sc.planeMat[p];
	if (material < 0 || material >= sc.matCount) {
		return 0.0f;
	}
	const float alpha = fminf(1.0f, fmaxf(0.0f, sc.matAlpha[material]));
	const float scatter = fminf(1.0f, fmaxf(0.0f, sc.matSigma[material]));
	return sqrtf(fmaxf(0.0f, (1.0f - alpha) * (1.0f - scatter)));
}

// Intersects image -> next with the plane and validates the u/v bounds.
// Both sides of the plane are required, exactly like the CPU solver.
__device__ __forceinline__ bool backtrackPlane(const SpecularScene& sc, int p,
											   float fromX, float fromY,
											   float fromZ,
											   float toX, float toY,
											   float toZ,
											   float* outX, float* outY,
											   float* outZ)
{
	const float nx = sc.planeN[p * 3];
	const float ny = sc.planeN[p * 3 + 1];
	const float nz = sc.planeN[p * 3 + 2];
	const float fromDistance = nx * fromX + ny * fromY + nz * fromZ
		- sc.planeD[p];
	const float toDistance = nx * toX + ny * toY + nz * toZ - sc.planeD[p];
	if (fromDistance >= -PATH_EPS || toDistance <= PATH_EPS) {
		return false;
	}
	const float denominator = fromDistance - toDistance;
	if (fabsf(denominator) <= PATH_EPS) {
		return false;
	}
	const float t = fromDistance / denominator;
	if (!(t > 0.0f && t < 1.0f)) {
		return false;
	}
	const float px = fromX + (toX - fromX) * t;
	const float py = fromY + (toY - fromY) * t;
	const float pz = fromZ + (toZ - fromZ) * t;
	float u;
	float v;
	if (fabsf(nx) >= 0.5f) {
		u = py;
		v = pz;
	} else if (fabsf(ny) >= 0.5f) {
		u = px;
		v = pz;
	} else {
		u = px;
		v = py;
	}
	if (u < sc.planeMinU[p] - BOUNDS_MARGIN
		|| u > sc.planeMaxU[p] + BOUNDS_MARGIN) {
		return false;
	}
	if (v < sc.planeMinV[p] - BOUNDS_MARGIN
		|| v > sc.planeMaxV[p] + BOUNDS_MARGIN) {
		return false;
	}
	*outX = px;
	*outY = py;
	*outZ = pz;
	return true;
}

__device__ __forceinline__ bool legClear(const SpecularScene& sc,
										 float ax, float ay, float az,
										 float bx, float by, float bz)
{
	// Reflection points lie exactly on a wall face. Pull both ends of the
	// leg into the air volume so the DDA tie-break at t = 0 cannot test the
	// solid cell that starts at the face. This is the CUDA counterpart of the
	// CPU solver's PATH_INSET on occlusion legs.
	float vx = bx - ax;
	float vy = by - ay;
	float vz = bz - az;
	float distance = sqrtf(vx * vx + vy * vy + vz * vz);
	if (distance < 1.0e-4f) {
		return true;
	}
	float inset = fminf(0.05f, distance * 0.25f) / distance;
	float sx0 = ax + vx * inset;
	float sy0 = ay + vy * inset;
	float sz0 = az + vz * inset;
	float sx1 = bx - vx * inset;
	float sy1 = by - vy * inset;
	float sz1 = bz - vz * inset;
	return segmentClearLocal(sc.solid, sc.sx, sc.sy, sc.sz,
		sx0 - sc.ox, sy0 - sc.oy, sz0 - sc.oz,
		sx1 - sc.ox, sy1 - sc.oy, sz1 - sc.oz);
}

__device__ __forceinline__ void emitTap(const SpecularScene& sc, int channel,
										int speaker, float delay, float dirX,
										float dirY, float dirZ, float gain,
										int order, int sequence,
										float pointX, float pointY,
										float pointZ)
{
	const int slot = atomicAdd(sc.outCount, 1);
	if (slot >= sc.capacity) {
		return;
	}
	sc.outDelay[slot] = delay;
	sc.outGain[slot] = gain;
	sc.outDir[slot * 3] = dirX;
	sc.outDir[slot * 3 + 1] = dirY;
	sc.outDir[slot * 3 + 2] = dirZ;
	sc.outOrder[slot] = order;
	sc.outChannel[slot] = channel;
	sc.outSpeaker[slot] = speaker;
	sc.outSeq[slot] = sequence;
	sc.outPoint[slot * 3] = pointX;
	sc.outPoint[slot * 3 + 1] = pointY;
	sc.outPoint[slot * 3 + 2] = pointZ;
}

template <int ORDER>
__device__ __forceinline__ void solveSequence(const SpecularScene& sc,
											  int sequence, int speaker)
{
	const int channel = sc.spChan[speaker];
	if (channel < 0 || channel >= 6) {
		return;
	}
	const float speakerGain = sc.spGain[speaker];
	if (!(speakerGain > 0.0f)) {
		return;
	}
	const int* seq = sc.seqPlanes + sequence * SEQ_STRIDE;
	const int p0 = seq[0];
	const int p1 = seq[1];
	const int p2 = seq[2];
	const int p3 = seq[3];

	const float sourceX = sc.spPos[speaker * 3];
	const float sourceY = sc.spPos[speaker * 3 + 1];
	const float sourceZ = sc.spPos[speaker * 3 + 2];
	const float directX = sourceX - sc.lx;
	const float directY = sourceY - sc.ly;
	const float directZ = sourceZ - sc.lz;
	const float direct = sqrtf(directX * directX + directY * directY
		+ directZ * directZ);

	// Mirror chain. The gain product is a true upper bound, so it prunes
	// before the (more expensive) reflection-point reconstruction.
	float gain = 1.0f;
	float image1X;
	float image1Y;
	float image1Z;
	if (!mirrorAndCheck(sc, p0, sourceX, sourceY, sourceZ,
		&image1X, &image1Y, &image1Z)) {
		return;
	}
	gain *= planePressure(sc, p0);
	if (gain < sc.minGain) {
		return;
	}
	float image2X;
	float image2Y;
	float image2Z;
	if (!mirrorAndCheck(sc, p1, image1X, image1Y, image1Z,
		&image2X, &image2Y, &image2Z)) {
		return;
	}
	gain *= planePressure(sc, p1);
	if (gain < sc.minGain) {
		return;
	}
	float image3X = 0.0f;
	float image3Y = 0.0f;
	float image3Z = 0.0f;
	if (ORDER >= 3) {
		if (!mirrorAndCheck(sc, p2, image2X, image2Y, image2Z,
			&image3X, &image3Y, &image3Z)) {
			return;
		}
		gain *= planePressure(sc, p2);
		if (gain < sc.minGain) {
			return;
		}
	}
	float image4X = 0.0f;
	float image4Y = 0.0f;
	float image4Z = 0.0f;
	if (ORDER >= 4) {
		if (!mirrorAndCheck(sc, p3, image3X, image3Y, image3Z,
			&image4X, &image4Y, &image4Z)) {
			return;
		}
		gain *= planePressure(sc, p3);
		if (gain < sc.minGain) {
			return;
		}
	}

	// The final image-to-listener distance is exactly the path length, so the
	// delay window is checked before backtracing.
	float finalX;
	float finalY;
	float finalZ;
	if (ORDER == 2) {
		finalX = image2X;
		finalY = image2Y;
		finalZ = image2Z;
	} else if (ORDER == 3) {
		finalX = image3X;
		finalY = image3Y;
		finalZ = image3Z;
	} else {
		finalX = image4X;
		finalY = image4Y;
		finalZ = image4Z;
	}
	const float pathX = finalX - sc.lx;
	const float pathY = finalY - sc.ly;
	const float pathZ = finalZ - sc.lz;
	const float pathLength = sqrtf(pathX * pathX + pathY * pathY
		+ pathZ * pathZ);
	if (!(pathLength > direct + PATH_EPS)) {
		return;
	}
	const float relativeSeconds = (pathLength - direct) * sc.metersPerBlock
		/ sc.speedOfSound;
	if (relativeSeconds < MIN_DELAY_SECONDS
		|| relativeSeconds > sc.maxDelaySeconds) {
		return;
	}

	// Backtrack the reflection points from the listener towards the source.
	float r0X = 0.0f;
	float r0Y = 0.0f;
	float r0Z = 0.0f;
	float r1X = 0.0f;
	float r1Y = 0.0f;
	float r1Z = 0.0f;
	bool visible;
	if (ORDER == 2) {
		if (!backtrackPlane(sc, p1, finalX, finalY, finalZ,
			sc.lx, sc.ly, sc.lz, &r1X, &r1Y, &r1Z)) {
			return;
		}
		if (!backtrackPlane(sc, p0, image1X, image1Y, image1Z,
			r1X, r1Y, r1Z, &r0X, &r0Y, &r0Z)) {
			return;
		}
		visible = legClear(sc, sourceX, sourceY, sourceZ, r0X, r0Y, r0Z)
			&& legClear(sc, r0X, r0Y, r0Z, r1X, r1Y, r1Z)
			&& legClear(sc, r1X, r1Y, r1Z, sc.lx, sc.ly, sc.lz);
	} else if (ORDER == 3) {
		float r2X;
		float r2Y;
		float r2Z;
		if (!backtrackPlane(sc, p2, finalX, finalY, finalZ,
			sc.lx, sc.ly, sc.lz, &r2X, &r2Y, &r2Z)) {
			return;
		}
		if (!backtrackPlane(sc, p1, image2X, image2Y, image2Z,
			r2X, r2Y, r2Z, &r1X, &r1Y, &r1Z)) {
			return;
		}
		if (!backtrackPlane(sc, p0, image1X, image1Y, image1Z,
			r1X, r1Y, r1Z, &r0X, &r0Y, &r0Z)) {
			return;
		}
		visible = legClear(sc, sourceX, sourceY, sourceZ, r0X, r0Y, r0Z)
			&& legClear(sc, r0X, r0Y, r0Z, r1X, r1Y, r1Z)
			&& legClear(sc, r1X, r1Y, r1Z, r2X, r2Y, r2Z)
			&& legClear(sc, r2X, r2Y, r2Z, sc.lx, sc.ly, sc.lz);
	} else {
		float r2X;
		float r2Y;
		float r2Z;
		float r3X;
		float r3Y;
		float r3Z;
		if (!backtrackPlane(sc, p3, finalX, finalY, finalZ,
			sc.lx, sc.ly, sc.lz, &r3X, &r3Y, &r3Z)) {
			return;
		}
		if (!backtrackPlane(sc, p2, image3X, image3Y, image3Z,
			r3X, r3Y, r3Z, &r2X, &r2Y, &r2Z)) {
			return;
		}
		if (!backtrackPlane(sc, p1, image2X, image2Y, image2Z,
			r2X, r2Y, r2Z, &r1X, &r1Y, &r1Z)) {
			return;
		}
		if (!backtrackPlane(sc, p0, image1X, image1Y, image1Z,
			r1X, r1Y, r1Z, &r0X, &r0Y, &r0Z)) {
			return;
		}
		visible = legClear(sc, sourceX, sourceY, sourceZ, r0X, r0Y, r0Z)
			&& legClear(sc, r0X, r0Y, r0Z, r1X, r1Y, r1Z)
			&& legClear(sc, r1X, r1Y, r1Z, r2X, r2Y, r2Z)
			&& legClear(sc, r2X, r2Y, r2Z, r3X, r3Y, r3Z)
			&& legClear(sc, r3X, r3Y, r3Z, sc.lx, sc.ly, sc.lz);
	}
	if (!visible) {
		return;
	}

	const float tapGain = gain * speakerGain
		/ fmaxf(1.0f, pathLength * sc.metersPerBlock);
	if (!(tapGain > 0.0f)) {
		return;
	}
	// Arrival direction: listener -> first reflection point. A degenerate
	// point falls back to the apparent (image) direction.
	float dirX = r0X - sc.lx;
	float dirY = r0Y - sc.ly;
	float dirZ = r0Z - sc.lz;
	float length = sqrtf(dirX * dirX + dirY * dirY + dirZ * dirZ);
	if (length < 1.0e-6f) {
		dirX = pathX;
		dirY = pathY;
		dirZ = pathZ;
		length = pathLength;
	}
	if (length < 1.0e-6f) {
		return;
	}
	emitTap(sc, channel, speaker, relativeSeconds + sc.directDelay,
		dirX / length, dirY / length, dirZ / length, tapGain, ORDER,
		sequence, r0X, r0Y, r0Z);
}

extern "C" __global__ void rt_specular(
	const float* __restrict__ planeN,
	const float* __restrict__ planeD,
	const float* __restrict__ planeMinU,
	const float* __restrict__ planeMaxU,
	const float* __restrict__ planeMinV,
	const float* __restrict__ planeMaxV,
	const int* __restrict__ planeMat,
	const float* __restrict__ matAlpha,
	const float* __restrict__ matSigma,
	int matCount,
	const unsigned char* __restrict__ solid,
	int sx, int sy, int sz,
	float ox, float oy, float oz,
	float lx, float ly, float lz,
	const float* __restrict__ spPos,
	const int* __restrict__ spChan,
	const float* __restrict__ spGain,
	int spCount,
	int maxOrder,
	const int* __restrict__ seqOrder,
	const int* __restrict__ seqPlanes,
	int seqCount,
	float maxDelaySeconds, float minGain, float directDelay,
	float metersPerBlock, float speedOfSound,
	float* __restrict__ outDelay,
	float* __restrict__ outGain,
	float* __restrict__ outDir,
	int* __restrict__ outOrder,
	int* __restrict__ outChannel,
	int* __restrict__ outSpeaker,
	int* __restrict__ outSeq,
	float* __restrict__ outPoint,
	int* __restrict__ outCount,
	int capacity)
{
	const int sequence = blockIdx.x * blockDim.x + threadIdx.x;
	if (sequence >= seqCount) {
		return;
	}
	const int order = seqOrder[sequence];
	if (order < 2 || order > maxOrder || order > 4) {
		return;
	}
	SpecularScene sc;
	sc.planeN = planeN;
	sc.planeD = planeD;
	sc.planeMinU = planeMinU;
	sc.planeMaxU = planeMaxU;
	sc.planeMinV = planeMinV;
	sc.planeMaxV = planeMaxV;
	sc.planeMat = planeMat;
	sc.matAlpha = matAlpha;
	sc.matSigma = matSigma;
	sc.matCount = matCount;
	sc.solid = solid;
	sc.sx = sx;
	sc.sy = sy;
	sc.sz = sz;
	sc.ox = ox;
	sc.oy = oy;
	sc.oz = oz;
	sc.lx = lx;
	sc.ly = ly;
	sc.lz = lz;
	sc.spPos = spPos;
	sc.spChan = spChan;
	sc.spGain = spGain;
	sc.seqPlanes = seqPlanes;
	sc.maxDelaySeconds = maxDelaySeconds;
	sc.minGain = minGain;
	sc.directDelay = directDelay;
	sc.metersPerBlock = metersPerBlock;
	sc.speedOfSound = speedOfSound;
	sc.outDelay = outDelay;
	sc.outGain = outGain;
	sc.outDir = outDir;
	sc.outOrder = outOrder;
	sc.outChannel = outChannel;
	sc.outSpeaker = outSpeaker;
	sc.outSeq = outSeq;
	sc.outPoint = outPoint;
	sc.outCount = outCount;
	sc.capacity = capacity;

	for (int speaker = 0; speaker < spCount; speaker++) {
		if (order == 2) {
			solveSequence<2>(sc, sequence, speaker);
		} else if (order == 3) {
			solveSequence<3>(sc, sequence, speaker);
		} else {
			solveSequence<4>(sc, sequence, speaker);
		}
	}
}
