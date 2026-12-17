package com.example.cinema.block.entity;

import com.example.cinema.Cinema;
import com.example.cinema.CinemaLog;
import com.example.cinema.block.ProjectorBlock;
import com.example.cinema.util.CinemaNames;
import com.example.cinema.util.CinemaValidation;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.Packet;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;

import java.util.Objects;

/**
 * Cinema projector optics and lamp state.
 *
 * <p>The block entity only stores installation parameters. All projection
 * geometry (lens rays, throw cone, keystone, focus) is derived on the client
 * from these values plus the paired screen, so the server can stay authoritative
 * for the configuration while the client keeps rendering cheap.
 */
public class ProjectorBlockEntity extends BlockEntity {
	public static final double MIN_THROW_RATIO = 0.6;
	public static final double MAX_THROW_RATIO = 4.0;
	public static final double MIN_FOCUS_DISTANCE = 0.25;
	public static final double MAX_FOCUS_DISTANCE = 64.0;
	public static final double MIN_KEYSTONE_DEGREES = -30.0;
	public static final double MAX_KEYSTONE_DEGREES = 30.0;
	public static final double MIN_BRIGHTNESS = 0.01;
	public static final double MAX_BRIGHTNESS = 1.0;
	public static final double MIN_AMBIENT_WASH = 0.0;
	public static final double MAX_AMBIENT_WASH = 1.0;

	private static final double DEFAULT_THROW_RATIO = 1.75;
	private static final float WARMUP_PER_TICK = 1.0f / 80.0f; // 4 s to full lamp
	private static final float COOLDOWN_PER_TICK = 1.0f / 40.0f; // 2 s to dark

	private double throwRatio = DEFAULT_THROW_RATIO;
	/** Negative means auto-focus on the paired screen. */
	private double focusDistance = -1.0;
	private double keystoneVerticalDegrees;
	private double keystoneHorizontalDegrees;
	private double brightness = 1.0;
	private double ambientWash = 0.18;
	private boolean powered = true;
	private boolean simFocus = true;
	private boolean simKeystone = true;
	private boolean simWash = true;
	private boolean simWarmup = true;
	private String name = "";
	private BlockPos receiverPos;
	/** Explicitly linked screen block; {@code null} means the projector has no screen. */
	private BlockPos screenPos;

	/** Client-local lamp output, 0..1. */
	private float lampLevel;

	public ProjectorBlockEntity(BlockPos pos, BlockState state) {
		super(Cinema.projectorBlockEntity, pos, state);
	}

	public static void tick(Level level, BlockPos pos, BlockState state, ProjectorBlockEntity projector) {
		projector.tickLamp();
		projector.tickReceiverLink(level);
		projector.tickScreenLink(level);
	}

	private void tickLamp() {
		float target = powered ? 1.0f : 0.0f;
		if (!simWarmup) {
			lampLevel = target;
			return;
		}
		float step = powered ? WARMUP_PER_TICK : COOLDOWN_PER_TICK;
		if (lampLevel < target) {
			lampLevel = Math.min(target, lampLevel + step);
		} else if (lampLevel > target) {
			lampLevel = Math.max(target, lampLevel - step);
		}
	}

	public String name() {
		return name;
	}

	public void setName(String value) {
		name = CinemaNames.sanitize(value);
		markUpdated();
	}

	/** The receiver that currently feeds this projector, or {@code null}. */
	public BlockPos receiverPos() {
		return receiverPos;
	}

	/** Explicitly linked screen block, or {@code null} when not linked. */
	public BlockPos screenPos() {
		return screenPos;
	}

	public void setScreenPos(BlockPos pos) {
		if (Objects.equals(screenPos, pos)) {
			return;
		}
		screenPos = pos;
		markUpdated();
	}

	public void clearScreen() {
		setScreenPos(null);
	}

	public void setReceiverPos(BlockPos pos) {
		if (Objects.equals(receiverPos, pos)) {
			return;
		}
		receiverPos = pos;
		markUpdated();
	}

	/** Clears the link only if it still belongs to the expected receiver. */
	public void clearReceiver(BlockPos expected) {
		if (receiverPos != null && receiverPos.equals(expected)) {
			setReceiverPos(null);
		}
	}

	private void tickReceiverLink(Level level) {
		if (level.isClientSide || receiverPos == null || level.getGameTime() % 20L != 0L) {
			return;
		}
		if (!level.isLoaded(receiverPos)) {
			return;
		}
		BlockEntity blockEntity = level.getBlockEntity(receiverPos);
		if (!(blockEntity instanceof AvReceiverBlockEntity receiver)
			|| !worldPosition.equals(receiver.videoTarget())) {
			setReceiverPos(null);
		}
	}

	private void tickScreenLink(Level level) {
		if (level.isClientSide || screenPos == null || level.getGameTime() % 20L != 0L) {
			return;
		}
		if (!level.isLoaded(screenPos)) {
			return;
		}
		if (!level.getBlockState(screenPos).is(Cinema.SCREEN_BLOCK)) {
			setScreenPos(null);
			return;
		}

		BlockPos owner = ScreenBlockEntity.findOwner(level, screenPos);
		if (owner == null) {
			ScreenBlockEntity.applyOwnerToConnected(level, screenPos, worldPosition);
			return;
		}
		if (owner.equals(worldPosition) || !level.isLoaded(owner)) {
			return;
		}
		if (level.getBlockEntity(owner) instanceof ProjectorBlockEntity other
			&& other.screenPos() != null
			&& ScreenBlockEntity.isSameScreen(level, other.screenPos(), screenPos)) {
			CinemaLog.info(CinemaLog.PAIRING, "cleared duplicate projector {} from screen {}",
				worldPosition.toShortString(), screenPos.toShortString());
			setScreenPos(null);
			return;
		}
		// The stored owner is stale (removed projector or re-linked elsewhere).
		ScreenBlockEntity.applyOwnerToConnected(level, screenPos, worldPosition);
	}

	/** World-space lens center. The lens sits just in front of the block face. */
	public Vec3 lensPosition() {
		Direction facing = getBlockState().getValue(ProjectorBlock.FACING);
		Vec3 front = new Vec3(facing.getStepX(), 0.0, facing.getStepZ());
		return Vec3.atLowerCornerOf(worldPosition)
			.add(0.5, 0.42, 0.5)
			.add(front.scale(0.52));
	}

	public double throwRatio() {
		return throwRatio;
	}

	public double focusDistance() {
		return focusDistance;
	}

	public double keystoneVerticalDegrees() {
		return keystoneVerticalDegrees;
	}

	public double keystoneHorizontalDegrees() {
		return keystoneHorizontalDegrees;
	}

	public double brightness() {
		return brightness;
	}

	public double ambientWash() {
		return ambientWash;
	}

	public boolean isPowered() {
		return powered;
	}

	public boolean isSimFocus() {
		return simFocus;
	}

	public boolean isSimKeystone() {
		return simKeystone;
	}

	public boolean isSimWash() {
		return simWash;
	}

	public boolean isSimWarmup() {
		return simWarmup;
	}

	public float lampLevel() {
		return lampLevel;
	}

	/** Effective lamp output after the warm-up ramp and the brightness trim. */
	public float opticalBrightness() {
		float lamp = simWarmup ? lampLevel : (powered ? 1.0f : 0.0f);
		return (float) Math.max(0.0, Math.min(MAX_BRIGHTNESS, lamp * brightness));
	}

	/** Negative means auto throw ratio derived from the paired screen. */
	public void setThrowRatio(double value) {
		throwRatio = value < 0.0 ? -1.0 : clamp(value, MIN_THROW_RATIO, MAX_THROW_RATIO);
		markUpdated();
	}

	public void setFocusDistance(double value) {
		focusDistance = value < 0.0 ? -1.0 : clamp(value, MIN_FOCUS_DISTANCE, MAX_FOCUS_DISTANCE);
		markUpdated();
	}

	public void setKeystone(double verticalDegrees, double horizontalDegrees) {
		keystoneVerticalDegrees = clamp(verticalDegrees, MIN_KEYSTONE_DEGREES, MAX_KEYSTONE_DEGREES);
		keystoneHorizontalDegrees = clamp(horizontalDegrees, MIN_KEYSTONE_DEGREES, MAX_KEYSTONE_DEGREES);
		markUpdated();
	}

	public void setBrightness(double value) {
		brightness = clamp(value, MIN_BRIGHTNESS, MAX_BRIGHTNESS);
		markUpdated();
	}

	public void setAmbientWash(double value) {
		ambientWash = clamp(value, MIN_AMBIENT_WASH, MAX_AMBIENT_WASH);
		markUpdated();
	}

	public void setPowered(boolean value) {
		powered = value;
		markUpdated();
	}

	public void setSimFocus(boolean value) {
		simFocus = value;
		markUpdated();
	}

	public void setSimKeystone(boolean value) {
		simKeystone = value;
		markUpdated();
	}

	public void setSimWash(boolean value) {
		simWash = value;
		markUpdated();
	}

	public void setSimWarmup(boolean value) {
		simWarmup = value;
		markUpdated();
	}

	/**
	 * Applies a complete validated GUI snapshot and sends one block update.
	 * The server calls this only after range/block/distance validation.
	 */
	public void applySettings(double throwRatio, double focusDistance,
							  double keystoneVertical, double keystoneHorizontal,
							  double brightness, double ambientWash, boolean powered,
							  boolean simFocus, boolean simKeystone,
							  boolean simWash, boolean simWarmup) {
		this.throwRatio = throwRatio < 0.0
			? -1.0
			: clamp(throwRatio, MIN_THROW_RATIO, MAX_THROW_RATIO);
		this.focusDistance = focusDistance < 0.0
			? -1.0
			: clamp(focusDistance, MIN_FOCUS_DISTANCE, MAX_FOCUS_DISTANCE);
		this.keystoneVerticalDegrees = clamp(keystoneVertical,
			MIN_KEYSTONE_DEGREES, MAX_KEYSTONE_DEGREES);
		this.keystoneHorizontalDegrees = clamp(keystoneHorizontal,
			MIN_KEYSTONE_DEGREES, MAX_KEYSTONE_DEGREES);
		this.brightness = clamp(brightness, MIN_BRIGHTNESS, MAX_BRIGHTNESS);
		this.ambientWash = clamp(ambientWash, MIN_AMBIENT_WASH, MAX_AMBIENT_WASH);
		this.powered = powered;
		this.simFocus = simFocus;
		this.simKeystone = simKeystone;
		this.simWash = simWash;
		this.simWarmup = simWarmup;
		markUpdated();
	}

	/** Debug/test hook: jump the lamp to a value without waiting for the ramp. */
	public void setLampLevel(float value) {
		lampLevel = Math.max(0.0f, Math.min(1.0f, value));
	}

	private void markUpdated() {
		setChanged();
		if (level != null && !level.isClientSide) {
			level.sendBlockUpdated(worldPosition, getBlockState(), getBlockState(), Block.UPDATE_CLIENTS);
		}
	}

	@Override
	public void setRemoved() {
		// Chunk unload also calls setRemoved(); only release the screen group
		// when the projector block itself was actually broken.
		if (wasActuallyRemoved() && screenPos != null && level.isLoaded(screenPos)) {
			ScreenBlockEntity.clearOwnerFor(level, screenPos, worldPosition);
		}
		super.setRemoved();
	}

	private boolean wasActuallyRemoved() {
		if (level == null || level.isClientSide) {
			return false;
		}
		ChunkPos chunkPos = new ChunkPos(worldPosition);
		LevelChunk chunk = level.getChunkSource().getChunkNow(chunkPos.x, chunkPos.z);
		if (chunk == null) {
			return false;
		}
		return !chunk.getBlockState(worldPosition).is(Cinema.PROJECTOR_BLOCK);
	}

	@Override
	protected void saveAdditional(CompoundTag tag, HolderLookup.Provider registries) {
		super.saveAdditional(tag, registries);
		tag.putDouble("throwRatio", throwRatio);
		tag.putDouble("focusDistance", focusDistance);
		tag.putDouble("keystoneVertical", keystoneVerticalDegrees);
		tag.putDouble("keystoneHorizontal", keystoneHorizontalDegrees);
		tag.putDouble("brightness", brightness);
		tag.putDouble("ambientWash", ambientWash);
		tag.putBoolean("powered", powered);
		tag.putBoolean("simFocus", simFocus);
		tag.putBoolean("simKeystone", simKeystone);
		tag.putBoolean("simWash", simWash);
		tag.putBoolean("simWarmup", simWarmup);
		tag.putString("name", name);
		if (receiverPos != null) {
			tag.putLong("receiverPos", receiverPos.asLong());
		}
		if (screenPos != null) {
			tag.putLong("screenPos", screenPos.asLong());
		}
	}

	@Override
	protected void loadAdditional(CompoundTag tag, HolderLookup.Provider registries) {
		super.loadAdditional(tag, registries);
		double savedThrowRatio = tag.getDouble("throwRatio");
		throwRatio = savedThrowRatio < 0.0
			? -1.0
			: clamp(savedThrowRatio == 0.0 ? DEFAULT_THROW_RATIO : savedThrowRatio,
				MIN_THROW_RATIO, MAX_THROW_RATIO);
		focusDistance = tag.contains("focusDistance")
			? (tag.getDouble("focusDistance") < 0.0
				? -1.0
				: clamp(tag.getDouble("focusDistance"), MIN_FOCUS_DISTANCE, MAX_FOCUS_DISTANCE))
			: -1.0;
		keystoneVerticalDegrees = clamp(tag.getDouble("keystoneVertical"),
			MIN_KEYSTONE_DEGREES, MAX_KEYSTONE_DEGREES);
		keystoneHorizontalDegrees = clamp(tag.getDouble("keystoneHorizontal"),
			MIN_KEYSTONE_DEGREES, MAX_KEYSTONE_DEGREES);
		brightness = clamp(tag.contains("brightness") ? tag.getDouble("brightness") : 1.0,
			MIN_BRIGHTNESS, MAX_BRIGHTNESS);
		ambientWash = clamp(tag.contains("ambientWash") ? tag.getDouble("ambientWash") : 0.18,
			MIN_AMBIENT_WASH, MAX_AMBIENT_WASH);
		powered = !tag.contains("powered") || tag.getBoolean("powered");
		simFocus = !tag.contains("simFocus") || tag.getBoolean("simFocus");
		simKeystone = !tag.contains("simKeystone") || tag.getBoolean("simKeystone");
		simWash = !tag.contains("simWash") || tag.getBoolean("simWash");
		simWarmup = !tag.contains("simWarmup") || tag.getBoolean("simWarmup");
		name = CinemaNames.sanitize(tag.getString("name"));
		receiverPos = tag.contains("receiverPos") ? BlockPos.of(tag.getLong("receiverPos")) : null;
		screenPos = tag.contains("screenPos") ? BlockPos.of(tag.getLong("screenPos")) : null;
	}

	@Override
	public CompoundTag getUpdateTag(HolderLookup.Provider registries) {
		return saveWithoutMetadata(registries);
	}

	@Override
	public Packet<ClientGamePacketListener> getUpdatePacket() {
		return ClientboundBlockEntityDataPacket.create(this);
	}

	private static double clamp(double value, double min, double max) {
		return CinemaValidation.clampToRange(value, min, max);
	}
}
