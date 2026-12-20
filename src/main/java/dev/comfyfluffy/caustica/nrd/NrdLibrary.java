package dev.comfyfluffy.caustica.nrd;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

/**
 * FFM bindings for the NVIDIA Real-Time Denoisers runtime ({@code NRD.dll}, NRD 4.17.x).
 *
 * <p>NRD is API-agnostic: this library only produces dispatch descriptions (shader bytecode pointer,
 * resource slots into the app-owned pools, constants and dispatch grid). All Vulkan work (image pools,
 * compute pipelines, descriptors and barriers) lives in {@link dev.comfyfluffy.caustica.rt.nrd.RtNrd}.
 * Struct sizes/offsets below were verified against NRD 4.17.3 with {@code native/nrd_probe}.
 */
public final class NrdLibrary {
	// ---- Layout constants (NRD 4.17.3, Windows x64 / Linux x64, C++ Itanium/MSVC ABI) ----
	public static final int INSTANCE_CREATION_SIZE = 48;
	public static final int INSTANCE_CREATION_DENOISERS = 32;
	public static final int INSTANCE_CREATION_DENOISERS_NUM = 40;

	public static final int LIBRARY_DESC_SIZE = 40;
	public static final int LIBRARY_SAMPLER_OFFSET = 0;
	public static final int LIBRARY_TEXTURE_OFFSET = 4;
	public static final int LIBRARY_CB_OFFSET = 8;
	public static final int LIBRARY_STORAGE_OFFSET = 12;
	public static final int LIBRARY_DENOISERS = 16;
	public static final int LIBRARY_DENOISERS_NUM = 24;
	public static final int LIBRARY_VERSION_MAJOR = 28;
	public static final int LIBRARY_VERSION_MINOR = 29;
	public static final int LIBRARY_VERSION_BUILD = 30;
	public static final int LIBRARY_NORMAL_ENCODING = 31;
	public static final int LIBRARY_ROUGHNESS_ENCODING = 32;

	public static final int COMMON_SETTINGS_SIZE = 432;
	public static final int CS_VIEW_TO_CLIP = 0;
	public static final int CS_VIEW_TO_CLIP_PREV = 64;
	public static final int CS_WORLD_TO_VIEW = 128;
	public static final int CS_WORLD_TO_VIEW_PREV = 192;
	public static final int CS_WORLD_PREV_TO_WORLD = 256;
	public static final int CS_MOTION_VECTOR_SCALE = 320;
	public static final int CS_CAMERA_JITTER = 332;
	public static final int CS_CAMERA_JITTER_PREV = 340;
	public static final int CS_RESOURCE_SIZE = 348;
	public static final int CS_RESOURCE_SIZE_PREV = 352;
	public static final int CS_RECT_SIZE = 356;
	public static final int CS_RECT_SIZE_PREV = 360;
	public static final int CS_VIEW_Z_SCALE = 364;
	public static final int CS_TIME_DELTA_BETWEEN_FRAMES = 368;
	public static final int CS_DENOISING_RANGE = 372;
	public static final int CS_DISOCCLUSION_THRESHOLD = 376;
	public static final int CS_DISOCCLUSION_THRESHOLD_ALTERNATE = 380;
	public static final int CS_SPLIT_SCREEN = 400;
	public static final int CS_DEBUG = 408;
	public static final int CS_RECT_ORIGIN = 412;
	public static final int CS_FRAME_INDEX = 420;
	public static final int CS_ACCUMULATION_MODE = 424;
	public static final int CS_IS_MV_WORLD = 425;
	public static final int CS_HISTORY_CONFIDENCE = 426;
	public static final int CS_DISOCCLUSION_MIX = 427;
	public static final int CS_VALIDATION = 428;

	public static final int ACCUMULATION_CONTINUE = 0;
	public static final int ACCUMULATION_RESTART = 1;
	public static final int ACCUMULATION_CLEAR_AND_RESTART = 2;

	public static final int REBLUR_SETTINGS_SIZE = 128;
	public static final int RS_HIT_DISTANCE_A = 0;
	public static final int RS_HIT_DISTANCE_B = 4;
	public static final int RS_HIT_DISTANCE_C = 8;
	public static final int RS_MAX_ACCUMULATED_FRAME_NUM = 40;
	public static final int RS_MAX_FAST_ACCUMULATED_FRAME_NUM = 44;
	public static final int RS_MAX_STABILIZED_FRAME_NUM = 48;
	public static final int RS_HISTORY_FIX_FRAME_NUM = 52;
	public static final int RS_DIFFUSE_PREPASS_BLUR_RADIUS = 68;
	public static final int RS_SPECULAR_PREPASS_BLUR_RADIUS = 72;
	public static final int RS_MIN_BLUR_RADIUS = 80;
	public static final int RS_MAX_BLUR_RADIUS = 84;
	public static final int RS_HIT_DISTANCE_RECONSTRUCTION_MODE = 121;
	public static final int RS_ENABLE_ANTI_FIREFLY = 122;
	public static final int HIT_DISTANCE_RECONSTRUCTION_AREA_3X3 = 1;
	public static final int HIT_DISTANCE_RECONSTRUCTION_AREA_5X5 = 2;

	public static final int SIGMA_SETTINGS_SIZE = 20;
	public static final int SS_LIGHT_DIRECTION = 0;
	public static final int SS_PLANE_DISTANCE_SENSITIVITY = 12;
	public static final int SS_MAX_STABILIZED_FRAME_NUM = 16;

	public static final int INSTANCE_DESC_SIZE = 112;
	public static final int ID_CB_SPACE = 0;
	public static final int ID_RESOURCES_SPACE = 4;
	public static final int ID_CB_REGISTER = 8;
	public static final int ID_SAMPLERS_BASE_REGISTER = 12;
	public static final int ID_RESOURCES_BASE_REGISTER = 16;
	public static final int ID_CB_MAX_DATA_SIZE = 20;
	public static final int ID_SAMPLERS = 24;
	public static final int ID_SAMPLERS_NUM = 32;
	public static final int ID_SHADER_ENTRY_POINT = 40;
	public static final int ID_PIPELINES = 48;
	public static final int ID_PIPELINES_NUM = 56;
	public static final int ID_PERMANENT_POOL = 64;
	public static final int ID_PERMANENT_POOL_SIZE = 72;
	public static final int ID_TRANSIENT_POOL = 80;
	public static final int ID_TRANSIENT_POOL_SIZE = 88;
	public static final int ID_DESCRIPTOR_POOL_DESC = 92;
	public static final int ID_POOL_PER_SET_TEXTURES = 92;
	public static final int ID_POOL_PER_SET_STORAGE = 96;
	public static final int ID_POOL_TOTAL_TEXTURES = 100;
	public static final int ID_POOL_TOTAL_STORAGE = 104;
	public static final int ID_POOL_SETS_MAX = 108;

	public static final int PIPELINE_DESC_SIZE = 320;
	public static final int PD_SPIRV_BYTECODE = 32;
	public static final int PD_SPIRV_SIZE = 40;
	public static final int PD_RESOURCE_RANGES = 48;
	public static final int PD_RESOURCE_RANGES_NUM = 56;
	public static final int PD_HAS_CONSTANT_DATA = 60;
	public static final int PD_SHADER_IDENTIFIER = 61;

	public static final int RESOURCE_RANGE_SIZE = 8;
	public static final int TEXTURE_DESC_SIZE = 8;
	public static final int TEXTURE_DESC_FORMAT = 0;
	public static final int TEXTURE_DESC_DOWNSAMPLE = 4;

	public static final int DISPATCH_DESC_SIZE = 56;
	public static final int DD_NAME = 0;
	public static final int DD_IDENTIFIER = 8;
	public static final int DD_RESOURCES = 16;
	public static final int DD_RESOURCES_NUM = 24;
	public static final int DD_CONSTANT_DATA = 32;
	public static final int DD_CONSTANT_DATA_SIZE = 40;
	public static final int DD_CONSTANT_DATA_MATCHES_PREVIOUS = 44;
	public static final int DD_PIPELINE_INDEX = 46;
	public static final int DD_GRID_WIDTH = 48;
	public static final int DD_GRID_HEIGHT = 50;

	public static final int RESOURCE_DESC_SIZE = 12;
	public static final int RD_DESCRIPTOR_TYPE = 0;
	public static final int RD_TYPE = 4;
	public static final int RD_INDEX_IN_POOL = 8;

	// ---- Enums ----
	public static final int DENOISER_REBLUR_DIFFUSE_SPECULAR = 6;
	public static final int DENOISER_SIGMA_SHADOW = 16;
	public static final int DESCRIPTOR_TEXTURE = 0;
	public static final int DESCRIPTOR_STORAGE_TEXTURE = 1;
	public static final int RES_IN_MV = 0;
	public static final int RES_IN_NORMAL_ROUGHNESS = 1;
	public static final int RES_IN_VIEWZ = 2;
	public static final int RES_IN_DIFF_RADIANCE_HITDIST = 6;
	public static final int RES_IN_SPEC_RADIANCE_HITDIST = 7;
	public static final int RES_IN_PENUMBRA = 15;
	public static final int RES_OUT_DIFF_RADIANCE_HITDIST = 18;
	public static final int RES_OUT_SPEC_RADIANCE_HITDIST = 19;
	public static final int RES_OUT_SHADOW_TRANSLUCENCY = 27;
	public static final int RES_TRANSIENT_POOL = 30;
	public static final int RES_PERMANENT_POOL = 31;
	public static final int RESULT_SUCCESS = 0;

	private static final ValueLayout.OfInt I32 = ValueLayout.JAVA_INT;
	private static final ValueLayout.OfLong I64 = ValueLayout.JAVA_LONG;

	/** Default-initialized NRD 4.17.3 settings templates, captured from the C++ probe. */
	private static final byte[] DEFAULT_COMMON_SETTINGS = Base64.getDecoder().decode(
			"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
					+ "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
					+ "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
					+ "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAgD8AAAAAAAAAAAAAAAAAAAAAAACAPwAA"
					+ "AAAAAAAAAAAAAAAAAAAAAIA/AAAAAAAAAAAAAAAAAAAAAAAAgD8AAIA/AACAPwAAAAAAAAAAAAAAAAAAAAAAAAAA"
					+ "AAAAAAAAAAAAAAAAAAAAAAAAgD8AAAAAACT0SArXIzzNzEw9AMB5RADAeUQAwHlErMWnOAAAAAAPJw8nAAAA"
					+ "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA");
	private static final byte[] DEFAULT_REBLUR_SETTINGS = Base64.getDecoder().decode(
			"AABAQM3MzD0AAKBBAAAAQAAAQEAAAAAAAwAAAAAAgD/NzEw+zcxMPx4AAAAGAAAAPwAAAAMAAAAOAAAADgAAAAAA"
					+ "AEAAAPBBAABIQs3MzD0AAIA/AADwQZqZGT6amRk+CtejPAAAAD9mZmY/AAAAQAAAgEAAAIBAAAABAAAAbgA=");

	public record DenoiserDesc(int identifier, int denoiser) {
	}

	public record Pipeline(long spirvAddress, long spirvSize, int[] rangeDescriptorType, int[] rangeDescriptorCount,
	                       boolean hasConstantData, String shaderName) {
	}

	public record PoolTexture(int format, int downsampleFactor) {
	}

	public record DescriptorPoolLimits(int perSetTextures, int perSetStorageTextures, int totalTextures,
	                                   int totalStorageTextures, int setsMaxNum) {
	}

	public record InstanceDesc(int cbSpace, int resourcesSpace, int cbRegister, int samplersBaseRegister,
	                           int resourcesBaseRegister, int cbMaxDataSize, int samplersNum, String shaderEntryPoint,
	                           List<Pipeline> pipelines, List<PoolTexture> permanentPool,
	                           List<PoolTexture> transientPool, DescriptorPoolLimits poolLimits) {
	}

	public record DispatchResource(int descriptorType, int type, int indexInPool) {
	}

	public record Dispatch(long name, int identifier, List<DispatchResource> resources, long constantBufferAddress,
	                       int constantBufferSize, boolean constantsMatchPrevious, int pipelineIndex, int gridWidth,
	                       int gridHeight) {
	}

	private final MethodHandle createInstance;
	private final MethodHandle destroyInstance;
	private final MethodHandle getLibraryDesc;
	private final MethodHandle getInstanceDesc;
	private final MethodHandle setCommonSettings;
	private final MethodHandle setDenoiserSettings;
	private final MethodHandle getComputeDispatches;

	private NrdLibrary(SymbolLookup lookup) {
		Linker linker = Linker.nativeLinker();
		this.createInstance = linker.downcallHandle(symbol(lookup, "CreateInstance"), FunctionDescriptor.of(I32,
				ValueLayout.ADDRESS, ValueLayout.ADDRESS));
		this.destroyInstance = linker.downcallHandle(symbol(lookup, "DestroyInstance"),
				FunctionDescriptor.ofVoid(ValueLayout.ADDRESS));
		this.getLibraryDesc = linker.downcallHandle(symbol(lookup, "GetLibraryDesc"),
				FunctionDescriptor.of(ValueLayout.ADDRESS));
		this.getInstanceDesc = linker.downcallHandle(symbol(lookup, "GetInstanceDesc"),
				FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS));
		this.setCommonSettings = linker.downcallHandle(symbol(lookup, "SetCommonSettings"),
				FunctionDescriptor.of(I32, ValueLayout.ADDRESS, ValueLayout.ADDRESS));
		this.setDenoiserSettings = linker.downcallHandle(symbol(lookup, "SetDenoiserSettings"),
				FunctionDescriptor.of(I32, ValueLayout.ADDRESS, I32, ValueLayout.ADDRESS));
		this.getComputeDispatches = linker.downcallHandle(symbol(lookup, "GetComputeDispatches"),
				FunctionDescriptor.of(I32, ValueLayout.ADDRESS, ValueLayout.ADDRESS, I32, ValueLayout.ADDRESS,
						ValueLayout.ADDRESS));
	}

	private static MemorySegment symbol(SymbolLookup lookup, String name) {
		return lookup.find(name).orElseThrow(() -> new IllegalStateException("NRD export missing: " + name));
	}

	public static NrdLibrary load(Path dll) {
		SymbolLookup lookup = SymbolLookup.libraryLookup(dll.toAbsolutePath(), Arena.global());
		return new NrdLibrary(lookup);
	}

	// ---- Exports ----

	public MemorySegment libraryDesc() {
		try {
			return ((MemorySegment) getLibraryDesc.invokeExact()).reinterpret(LIBRARY_DESC_SIZE);
		} catch (Throwable t) {
			throw propagate(t);
		}
	}

	public MemorySegment createInstance(MemorySegment creationDesc, MemorySegment outInstance) {
		try {
			int rc = (int) createInstance.invokeExact(creationDesc, outInstance);
			if (rc != RESULT_SUCCESS) {
				throw new IllegalStateException("nrdCreateInstance failed: " + rc);
			}
			return outInstance.get(ValueLayout.ADDRESS, 0);
		} catch (Throwable t) {
			throw propagate(t);
		}
	}

	public void destroyInstance(MemorySegment instance) {
		try {
			destroyInstance.invokeExact(instance);
		} catch (Throwable t) {
			throw propagate(t);
		}
	}

	public MemorySegment instanceDesc(MemorySegment instance) {
		try {
			return ((MemorySegment) getInstanceDesc.invokeExact(instance)).reinterpret(INSTANCE_DESC_SIZE);
		} catch (Throwable t) {
			throw propagate(t);
		}
	}

	public void setCommonSettings(MemorySegment instance, MemorySegment settings) {
		try {
			int rc = (int) setCommonSettings.invokeExact(instance, settings);
			if (rc != RESULT_SUCCESS) {
				throw new IllegalStateException("nrdSetCommonSettings failed: " + rc);
			}
		} catch (Throwable t) {
			throw propagate(t);
		}
	}

	public void setDenoiserSettings(MemorySegment instance, int identifier, MemorySegment settings) {
		try {
			int rc = (int) setDenoiserSettings.invokeExact(instance, identifier, settings);
			if (rc != RESULT_SUCCESS) {
				throw new IllegalStateException("nrdSetDenoiserSettings failed: " + rc);
			}
		} catch (Throwable t) {
			throw propagate(t);
		}
	}

	/**
	 * Fetch this frame's dispatch list. {@code identifiers} is a {@code uint32_t[]} buffer, {@code outDescs}
	 * receives the {@code const DispatchDesc*} address and {@code outCount} the count. The returned pointers
	 * stay valid until the next call.
	 */
	public int getComputeDispatches(MemorySegment instance, MemorySegment identifiers, int identifierCount,
	                                MemorySegment outDescs, MemorySegment outCount) {
		try {
			return (int) getComputeDispatches.invokeExact(instance, identifiers, identifierCount, outDescs, outCount);
		} catch (Throwable t) {
			throw propagate(t);
		}
	}

	private static RuntimeException propagate(Throwable t) {
		if (t instanceof RuntimeException runtime) {
			return runtime;
		}
		if (t instanceof Error error) {
			throw error;
		}
		return new IllegalStateException(t);
	}

	// ---- Struct builders ----

	/** Build a zero-initialized {@link #COMMON_SETTINGS_SIZE} block pre-filled with NRD defaults. */
	public static MemorySegment newCommonSettings(Arena arena) {
		MemorySegment seg = arena.allocate(COMMON_SETTINGS_SIZE, 16);
		MemorySegment.copy(DEFAULT_COMMON_SETTINGS, 0, seg, ValueLayout.JAVA_BYTE, 0, COMMON_SETTINGS_SIZE);
		return seg;
	}

	/** Default {@link #SIGMA_SETTINGS_SIZE}-byte SigmaSettings block (linear defaults, stabilization 5 frames). */
	public static MemorySegment newSigmaSettings(Arena arena) {
		MemorySegment seg = arena.allocate(SIGMA_SETTINGS_SIZE, 4);
		seg.set(ValueLayout.JAVA_FLOAT, SS_PLANE_DISTANCE_SENSITIVITY, 0.02f);
		seg.set(ValueLayout.JAVA_INT, SS_MAX_STABILIZED_FRAME_NUM, 5);
		return seg;
	}

	/** Default ReblurSettings block (maxAccumulatedFrameNum 30, prepass blur 30/50, anti-firefly on). */
	public static MemorySegment newReblurSettings(Arena arena) {
		MemorySegment seg = arena.allocate(REBLUR_SETTINGS_SIZE, 16);
		MemorySegment.copy(DEFAULT_REBLUR_SETTINGS, 0, seg, ValueLayout.JAVA_BYTE, 0, REBLUR_SETTINGS_SIZE);
		return seg;
	}

	/** Fill {@code InstanceCreationDesc} (48 bytes) for the given denoiser descriptors. */
	public static MemorySegment writeInstanceCreationDesc(Arena arena, DenoiserDesc... denoisers) {
		MemorySegment desc = arena.allocate(INSTANCE_CREATION_SIZE, 16);
		MemorySegment array = arena.allocate((long) denoisers.length * 8L, 8);
		for (int i = 0; i < denoisers.length; i++) {
			array.set(I32, i * 8L, denoisers[i].identifier());
			array.set(I32, i * 8L + 4, denoisers[i].denoiser());
		}
		desc.set(ValueLayout.ADDRESS, INSTANCE_CREATION_DENOISERS, array);
		desc.set(I32, INSTANCE_CREATION_DENOISERS_NUM, denoisers.length);
		return desc;
	}

	// ---- Struct readers ----

	public static int samplerOffset(MemorySegment lib) {
		return lib.get(I32, LIBRARY_SAMPLER_OFFSET);
	}

	public static int textureOffset(MemorySegment lib) {
		return lib.get(I32, LIBRARY_TEXTURE_OFFSET);
	}

	public static int constantBufferOffset(MemorySegment lib) {
		return lib.get(I32, LIBRARY_CB_OFFSET);
	}

	public static int storageOffset(MemorySegment lib) {
		return lib.get(I32, LIBRARY_STORAGE_OFFSET);
	}

	public static int normalEncoding(MemorySegment lib) {
		return lib.get(ValueLayout.JAVA_BYTE, LIBRARY_NORMAL_ENCODING) & 0xFF;
	}

	public static int roughnessEncoding(MemorySegment lib) {
		return lib.get(ValueLayout.JAVA_BYTE, LIBRARY_ROUGHNESS_ENCODING) & 0xFF;
	}

	public static String version(MemorySegment lib) {
		return (lib.get(ValueLayout.JAVA_BYTE, LIBRARY_VERSION_MAJOR) & 0xFF) + "."
				+ (lib.get(ValueLayout.JAVA_BYTE, LIBRARY_VERSION_MINOR) & 0xFF) + "."
				+ (lib.get(ValueLayout.JAVA_BYTE, LIBRARY_VERSION_BUILD) & 0xFF);
	}

	public static InstanceDesc readInstanceDesc(MemorySegment d) {
		int cbSpace = d.get(I32, ID_CB_SPACE);
		int resourcesSpace = d.get(I32, ID_RESOURCES_SPACE);
		int cbRegister = d.get(I32, ID_CB_REGISTER);
		int samplersBase = d.get(I32, ID_SAMPLERS_BASE_REGISTER);
		int resourcesBase = d.get(I32, ID_RESOURCES_BASE_REGISTER);
		int cbMaxData = d.get(I32, ID_CB_MAX_DATA_SIZE);
		int samplersNum = d.get(I32, ID_SAMPLERS_NUM);
		String entry = readCString(d.get(ValueLayout.ADDRESS, ID_SHADER_ENTRY_POINT));
		int pipelinesNum = d.get(I32, ID_PIPELINES_NUM);
		MemorySegment pipelinesPtr = d.get(ValueLayout.ADDRESS, ID_PIPELINES)
				.reinterpret((long) pipelinesNum * PIPELINE_DESC_SIZE);
		List<Pipeline> pipelines = new ArrayList<>(pipelinesNum);
		for (int i = 0; i < pipelinesNum; i++) {
			MemorySegment p = pipelinesPtr.asSlice((long) i * PIPELINE_DESC_SIZE, PIPELINE_DESC_SIZE);
			MemorySegment bytecode = p.get(ValueLayout.ADDRESS, PD_SPIRV_BYTECODE);
			long size = p.get(I64, PD_SPIRV_SIZE);
			int rangesNum = p.get(I32, PD_RESOURCE_RANGES_NUM);
			MemorySegment rangesPtr = p.get(ValueLayout.ADDRESS, PD_RESOURCE_RANGES)
					.reinterpret((long) rangesNum * RESOURCE_RANGE_SIZE);
			int[] types = new int[rangesNum];
			int[] counts = new int[rangesNum];
			for (int r = 0; r < rangesNum; r++) {
				MemorySegment range = rangesPtr.asSlice((long) r * RESOURCE_RANGE_SIZE, RESOURCE_RANGE_SIZE);
				types[r] = range.get(I32, 0);
				counts[r] = range.get(I32, 4);
			}
			boolean hasConst = p.get(ValueLayout.JAVA_BYTE, PD_HAS_CONSTANT_DATA) != 0;
			String name = readCString(p.asSlice(PD_SHADER_IDENTIFIER, 256));
			pipelines.add(new Pipeline(bytecode.address(), size, types, counts, hasConst, name));
		}
		List<PoolTexture> permanent = readPool(d.get(ValueLayout.ADDRESS, ID_PERMANENT_POOL),
				d.get(I32, ID_PERMANENT_POOL_SIZE));
		List<PoolTexture> transientPool = readPool(d.get(ValueLayout.ADDRESS, ID_TRANSIENT_POOL),
				d.get(I32, ID_TRANSIENT_POOL_SIZE));
		DescriptorPoolLimits limits = new DescriptorPoolLimits(
				d.get(I32, ID_POOL_PER_SET_TEXTURES), d.get(I32, ID_POOL_PER_SET_STORAGE),
				d.get(I32, ID_POOL_TOTAL_TEXTURES), d.get(I32, ID_POOL_TOTAL_STORAGE), d.get(I32, ID_POOL_SETS_MAX));
		return new InstanceDesc(cbSpace, resourcesSpace, cbRegister, samplersBase, resourcesBase, cbMaxData,
				samplersNum, entry, List.copyOf(pipelines), permanent, transientPool, limits);
	}

	private static List<PoolTexture> readPool(MemorySegment ptr, int count) {
		List<PoolTexture> list = new ArrayList<>(count);
		if (count == 0) {
			return list;
		}
		ptr = MemorySegment.ofAddress(ptr.address()).reinterpret((long) count * TEXTURE_DESC_SIZE);
		for (int i = 0; i < count; i++) {
			MemorySegment t = ptr.asSlice((long) i * TEXTURE_DESC_SIZE, TEXTURE_DESC_SIZE);
			int format = t.get(I32, TEXTURE_DESC_FORMAT);
			int downsample = t.get(ValueLayout.JAVA_SHORT, TEXTURE_DESC_DOWNSAMPLE) & 0xFFFF;
			list.add(new PoolTexture(format, downsample));
		}
		return list;
	}

	public static List<Dispatch> readDispatches(MemorySegment descPtr, int count) {
		List<Dispatch> list = new ArrayList<>(count);
		if (count == 0 || descPtr == null || descPtr.address() == 0L) {
			return list;
		}
		descPtr = MemorySegment.ofAddress(descPtr.address()).reinterpret((long) count * DISPATCH_DESC_SIZE);
		for (int i = 0; i < count; i++) {
			MemorySegment d = descPtr.asSlice((long) i * DISPATCH_DESC_SIZE, DISPATCH_DESC_SIZE);
			long name = d.get(ValueLayout.ADDRESS, DD_NAME).address();
			int identifier = d.get(I32, DD_IDENTIFIER);
			int resNum = d.get(I32, DD_RESOURCES_NUM);
			MemorySegment resPtr = resNum == 0 ? MemorySegment.NULL
					: MemorySegment.ofAddress(d.get(ValueLayout.ADDRESS, DD_RESOURCES).address())
							.reinterpret((long) resNum * RESOURCE_DESC_SIZE);
			List<DispatchResource> resources = new ArrayList<>(resNum);
			for (int r = 0; r < resNum; r++) {
				MemorySegment rd = resPtr.asSlice((long) r * RESOURCE_DESC_SIZE, RESOURCE_DESC_SIZE);
				resources.add(new DispatchResource(rd.get(I32, RD_DESCRIPTOR_TYPE), rd.get(I32, RD_TYPE),
						rd.get(ValueLayout.JAVA_SHORT, RD_INDEX_IN_POOL) & 0xFFFF));
			}
			MemorySegment cbPtr = d.get(ValueLayout.ADDRESS, DD_CONSTANT_DATA);
			long cbAddress = cbPtr.address();
			int cbSize = d.get(I32, DD_CONSTANT_DATA_SIZE);
			boolean matches = d.get(ValueLayout.JAVA_BYTE, DD_CONSTANT_DATA_MATCHES_PREVIOUS) != 0;
			int pipelineIndex = d.get(ValueLayout.JAVA_SHORT, DD_PIPELINE_INDEX) & 0xFFFF;
			int gridWidth = d.get(ValueLayout.JAVA_SHORT, DD_GRID_WIDTH) & 0xFFFF;
			int gridHeight = d.get(ValueLayout.JAVA_SHORT, DD_GRID_HEIGHT) & 0xFFFF;
			list.add(new Dispatch(name, identifier, List.copyOf(resources), cbAddress, cbSize, matches,
					pipelineIndex, gridWidth, gridHeight));
		}
		return list;
	}

	public static String dispatchName(Dispatch d) {
		return readCString(MemorySegment.ofAddress(d.name()));
	}

	public static String readCString(MemorySegment ptr) {
		if (ptr == null || ptr.address() == 0L) {
			return "";
		}
		MemorySegment base = MemorySegment.ofAddress(ptr.address()).reinterpret(512);
		StringBuilder sb = new StringBuilder();
		for (int i = 0; i < 512; i++) {
			byte b = base.get(ValueLayout.JAVA_BYTE, i);
			if (b == 0) {
				break;
			}
			sb.append((char) (b & 0xFF));
		}
		return sb.toString();
	}

	public static byte[] readBytes(long address, int length) {
		byte[] out = new byte[length];
		if (length > 0) {
			MemorySegment.ofAddress(address).reinterpret(length).asByteBuffer().get(out);
		}
		return out;
	}
}
