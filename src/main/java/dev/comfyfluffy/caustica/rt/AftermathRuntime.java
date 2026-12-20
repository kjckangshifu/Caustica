package dev.comfyfluffy.caustica.rt;

import com.mojang.renderpearl.backend.vulkan.VulkanPhysicalDevice;
import dev.comfyfluffy.caustica.CausticaConfig;
import dev.comfyfluffy.caustica.CausticaMod;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Nsight Aftermath GPU crash dump integration (Aftermath SDK 2026.3, Vulkan).
 *
 * <p>{@code GFSDK_Aftermath_EnableGpuCrashDumps} must run before any Vulkan device is created, so
 * {@link VulkanDiagnostics#addDeviceFaultExtension} calls {@link #enableBeforeDeviceCreation} during
 * device selection. On a device loss the driver-side Aftermath tracker invokes our crash dump callback
 * on a free-threaded native thread; the callback writes {@code <name>.nv-gpudmp} (openable in Nsight
 * Graphics) plus a decoded {@code .json} summary into the game directory. {@link #onDeviceLost} polls
 * the SDK status so the process does not exit before the dump has been written.
 *
 * <p>The heavy diagnostics flags (resource tracking, automatic checkpoints, shader debug info) stay
 * behind {@code diagnostics.heavy-crash-diagnostics}; base crash dump collection is lightweight and
 * enabled by default via {@code diagnostics.gpu-crash-dumps}.
 */
public final class AftermathRuntime {
	private static final int API_VERSION = 0x21B; // GFSDK_Aftermath_Version_API (2.27, SDK 2026.3)
	private static final int WATCHED_VULKAN = 0x2; // GFSDK_Aftermath_GpuCrashDumpWatchedApiFlags_Vulkan
	private static final int FEATURE_DEFER_DEBUG_INFO = 0x1;
	private static final int RESULT_FAIL_MASK = 0xFFF00000;
	private static final int RESULT_FAIL = 0xBAD00000;

	private static final int STATUS_NOT_STARTED = 0;
	private static final int STATUS_COLLECTING_DATA = 1;
	private static final int STATUS_COLLECTING_FAILED = 2;
	private static final int STATUS_INVOKING_CALLBACK = 3;
	private static final int STATUS_FINISHED = 4;
	private static final int STATUS_UNKNOWN = 5;

	private static final int DESC_KEY_APPLICATION_NAME = 1;
	private static final int DESC_KEY_APPLICATION_VERSION = 2;
	private static final int DESC_KEY_USER_DEFINED = 0x10000;

	private static final int DECODER_FLAGS_ALL_INFO = 0x3FFF;
	private static final int DECODER_FLAGS_SHADER_MAPPING = 0x100;

	private static final long DUMP_WAIT_TIMEOUT_NANOS = TimeUnit.SECONDS.toNanos(5);
	private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", Locale.ROOT);

	private static final Object LOCK = new Object();
	private static final AtomicInteger DUMP_SEQUENCE = new AtomicInteger();

	private static boolean attempted;
	private static volatile boolean enabled;
	private static Arena arena;
	private static Linker linker;
	private static Path dumpDirectory;
	private static MethodHandle enableGpuCrashDumps;
	private static MethodHandle getCrashDumpStatus;
	private static MethodHandle getShaderDebugInfoIdentifier;
	private static MethodHandle createDecoder;
	private static MethodHandle generateJson;
	private static MethodHandle getJson;
	private static MethodHandle destroyDecoder;
	// Upcall stubs are kept in the long-lived arena so the callbacks stay valid for the JVM lifetime.
	private static MemorySegment crashDumpStub;
	private static MemorySegment shaderDebugStub;
	private static MemorySegment descriptionStub;
	private static volatile String lastDeviceLostOperation = "<none>";

	private AftermathRuntime() {
	}

	/** Whether the Aftermath SDK was loaded and crash dump collection enabled for this process. */
	public static boolean isEnabled() {
		return enabled;
	}

	/**
	 * Load the bundled Aftermath library and enable Vulkan GPU crash dumps. Must be called before the
	 * first Vulkan device is created; safe to call repeatedly (only the first call acts).
	 *
	 * @return true if crash dump collection is active for devices created after this call
	 */
	public static boolean enableBeforeDeviceCreation(VulkanPhysicalDevice physicalDevice) {
		synchronized (LOCK) {
			if (attempted) {
				return enabled;
			}
			attempted = true;
			if (!CausticaConfig.Rt.Diagnostics.GPU_CRASH_DUMPS.value()) {
				CausticaMod.LOGGER.info(
						"Nsight Aftermath GPU crash dumps disabled by config (diagnostics.gpu-crash-dumps = false)");
				return false;
			}
			try {
				int vendor = physicalDevice.vkPhysicalDeviceProperties().vendorID();
				if (vendor != 0x10DE) {
					CausticaMod.LOGGER.info("Nsight Aftermath GPU crash dumps skipped: non-NVIDIA device (vendor=0x{})",
							Integer.toHexString(vendor));
					return false;
				}
				dumpDirectory = resolveDumpDirectory();
				Path library = resolveLibraryPath();
				arena = Arena.ofShared();
				linker = Linker.nativeLinker();
				SymbolLookup lookup = SymbolLookup.libraryLookup(library, arena);

				enableGpuCrashDumps = linker.downcallHandle(require(lookup, "GFSDK_Aftermath_EnableGpuCrashDumps"),
						FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT,
								ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS,
								ValueLayout.ADDRESS, ValueLayout.ADDRESS));
				getCrashDumpStatus = linker.downcallHandle(require(lookup, "GFSDK_Aftermath_GetCrashDumpStatus"),
						FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS));
				getShaderDebugInfoIdentifier = linker.downcallHandle(
						require(lookup, "GFSDK_Aftermath_GetShaderDebugInfoIdentifier"),
						FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.ADDRESS,
								ValueLayout.JAVA_INT, ValueLayout.ADDRESS));
				createDecoder = linker.downcallHandle(require(lookup, "GFSDK_Aftermath_GpuCrashDump_CreateDecoder"),
						FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.ADDRESS,
								ValueLayout.JAVA_INT, ValueLayout.ADDRESS));
				generateJson = linker.downcallHandle(require(lookup, "GFSDK_Aftermath_GpuCrashDump_GenerateJSON"),
						FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT,
								ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS,
								ValueLayout.ADDRESS, ValueLayout.ADDRESS));
				getJson = linker.downcallHandle(require(lookup, "GFSDK_Aftermath_GpuCrashDump_GetJSON"),
						FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.JAVA_INT,
								ValueLayout.ADDRESS));
				destroyDecoder = linker.downcallHandle(require(lookup, "GFSDK_Aftermath_GpuCrashDump_DestroyDecoder"),
						FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS));

				MethodType sizeCallbackType = MethodType.methodType(void.class, MemorySegment.class, int.class,
						MemorySegment.class);
				FunctionDescriptor sizeCallbackDescriptor = FunctionDescriptor.ofVoid(ValueLayout.ADDRESS,
						ValueLayout.JAVA_INT, ValueLayout.ADDRESS);
				crashDumpStub = upcall("onGpuCrashDump", sizeCallbackType, sizeCallbackDescriptor);
				shaderDebugStub = upcall("onShaderDebugInfo", sizeCallbackType, sizeCallbackDescriptor);
				descriptionStub = upcall("onCrashDumpDescription",
						MethodType.methodType(void.class, MemorySegment.class, MemorySegment.class),
						FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS));

				int result = (int) enableGpuCrashDumps.invokeWithArguments(API_VERSION, WATCHED_VULKAN,
						FEATURE_DEFER_DEBUG_INFO, crashDumpStub, shaderDebugStub, descriptionStub,
						MemorySegment.NULL, MemorySegment.NULL);
				if (!succeeded(result)) {
					CausticaMod.LOGGER.warn("GFSDK_Aftermath_EnableGpuCrashDumps failed: 0x{}",
							Integer.toHexString(result));
					return false;
				}
				enabled = true;
				CausticaMod.LOGGER.info("Nsight Aftermath GPU crash dumps enabled (SDK 2026.3, Vulkan, dump dir {})",
						dumpDirectory.toAbsolutePath());
				return true;
			} catch (Throwable t) {
				CausticaMod.LOGGER.warn("Nsight Aftermath runtime unavailable; GPU crash dumps stay off", t);
				return false;
			}
		}
	}

	/**
	 * Called once from the device-lost report path: records the operation for the dump description and
	 * waits (bounded) for the asynchronous Aftermath dump callback to finish writing its files.
	 */
	public static void onDeviceLost(String operation) {
		lastDeviceLostOperation = operation == null ? "<unknown>" : operation;
		if (!enabled) {
			return;
		}
		try {
			int status = queryStatus();
			long deadline = System.nanoTime() + DUMP_WAIT_TIMEOUT_NANOS;
			while (status != STATUS_FINISHED && status != STATUS_COLLECTING_FAILED && System.nanoTime() < deadline) {
				Thread.sleep(50L);
				status = queryStatus();
			}
			if (status == STATUS_FINISHED) {
				CausticaMod.LOGGER.error("Nsight Aftermath GPU crash dump finished for device loss while {}",
						lastDeviceLostOperation);
			} else {
				CausticaMod.LOGGER.error("Nsight Aftermath GPU crash dump did not finish for device loss while {} (status={})",
						lastDeviceLostOperation, statusName(status));
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		} catch (Throwable t) {
			CausticaMod.LOGGER.error("Failed to poll Nsight Aftermath crash dump status", t);
		}
	}

	private static int queryStatus() {
		try (Arena tmp = Arena.ofConfined()) {
			MemorySegment out = tmp.allocate(ValueLayout.JAVA_INT);
			out.set(ValueLayout.JAVA_INT, 0, STATUS_UNKNOWN);
			int result = (int) getCrashDumpStatus.invokeWithArguments(out);
			if (!succeeded(result)) {
				return STATUS_UNKNOWN;
			}
			return out.get(ValueLayout.JAVA_INT, 0);
		} catch (Throwable t) {
			return STATUS_UNKNOWN;
		}
	}

	/** Upcall handler: a GPU crash dump was captured. Writes .nv-gpudmp and a decoded .json next to it. */
	private static void onGpuCrashDump(MemorySegment data, int size, MemorySegment userData) {
		if (data == null || data.address() == 0L || size <= 0) {
			return;
		}
		try {
			Path dir = dumpDirectory;
			if (dir == null) {
				return;
			}
			Files.createDirectories(dir);
			int sequence = DUMP_SEQUENCE.incrementAndGet();
			String baseName = "caustica-" + STAMP.format(LocalDateTime.now()) + "-"
					+ ProcessHandle.current().pid() + "-" + sequence;
			Path dumpPath = dir.resolve(baseName + ".nv-gpudmp");
			byte[] bytes = data.reinterpret(size).toArray(ValueLayout.JAVA_BYTE);
			Files.write(dumpPath, bytes);
			CausticaMod.LOGGER.error("Nsight Aftermath GPU crash dump written: {} ({} bytes)",
					dumpPath.toAbsolutePath(), bytes.length);
			writeDecodedJson(data, size, dir.resolve(baseName + ".json"));
		} catch (Throwable t) {
			CausticaMod.LOGGER.error("Failed to write Nsight Aftermath GPU crash dump", t);
		}
	}

	private static void writeDecodedJson(MemorySegment dump, int dumpSize, Path jsonPath) {
		try (Arena tmp = Arena.ofConfined()) {
			MemorySegment decoderOut = tmp.allocate(ValueLayout.ADDRESS);
			int result = (int) createDecoder.invokeWithArguments(API_VERSION, dump, dumpSize, decoderOut);
			if (!succeeded(result)) {
				CausticaMod.LOGGER.warn("Aftermath crash dump decoder creation failed: 0x{}", Integer.toHexString(result));
				return;
			}
			MemorySegment decoder = decoderOut.get(ValueLayout.ADDRESS, 0);
			try {
				MemorySegment jsonSize = tmp.allocate(ValueLayout.JAVA_INT);
				// No shader database is registered, so request every section except instruction→source mapping.
				int flags = DECODER_FLAGS_ALL_INFO & ~DECODER_FLAGS_SHADER_MAPPING;
				result = (int) generateJson.invokeWithArguments(decoder, flags, 0, MemorySegment.NULL,
						MemorySegment.NULL, MemorySegment.NULL, MemorySegment.NULL, jsonSize);
				if (!succeeded(result)) {
					CausticaMod.LOGGER.warn("Aftermath JSON generation failed: 0x{}", Integer.toHexString(result));
					return;
				}
				int jsonBytes = jsonSize.get(ValueLayout.JAVA_INT, 0);
				if (jsonBytes <= 0) {
					return;
				}
				MemorySegment buffer = tmp.allocate(jsonBytes + 1L);
				result = (int) getJson.invokeWithArguments(decoder, jsonBytes + 1, buffer);
				if (!succeeded(result)) {
					CausticaMod.LOGGER.warn("Aftermath JSON fetch failed: 0x{}", Integer.toHexString(result));
					return;
				}
				byte[] json = buffer.asSlice(0, jsonBytes).toArray(ValueLayout.JAVA_BYTE);
				int length = 0;
				while (length < json.length && json[length] != 0) {
					length++;
				}
				Files.writeString(jsonPath, new String(json, 0, length, StandardCharsets.UTF_8));
				CausticaMod.LOGGER.error("Nsight Aftermath crash dump summary written: {} ({} bytes)",
						jsonPath.toAbsolutePath(), length);
			} finally {
				destroyDecoder.invokeWithArguments(decoder);
			}
		} catch (Throwable t) {
			CausticaMod.LOGGER.warn("Failed to decode Nsight Aftermath crash dump to JSON", t);
		}
	}

	/** Upcall handler: driver-generated shader debug information (only with heavy diagnostics enabled). */
	private static void onShaderDebugInfo(MemorySegment data, int size, MemorySegment userData) {
		if (data == null || data.address() == 0L || size <= 0) {
			return;
		}
		try {
			Path dir = dumpDirectory;
			if (dir == null) {
				return;
			}
			try (Arena tmp = Arena.ofConfined()) {
				MemorySegment identifier = tmp.allocate(16);
				int result = (int) getShaderDebugInfoIdentifier.invokeWithArguments(API_VERSION, data, size, identifier);
				if (!succeeded(result)) {
					return;
				}
				long high = identifier.get(ValueLayout.JAVA_LONG, 0);
				long low = identifier.get(ValueLayout.JAVA_LONG, 8);
				Path shaderDir = dir.resolve("shader-debug");
				Files.createDirectories(shaderDir);
				Path file = shaderDir.resolve("shader-" + Long.toUnsignedString(high) + "-"
						+ Long.toUnsignedString(low) + ".nvdbg");
				Files.write(file, data.reinterpret(size).toArray(ValueLayout.JAVA_BYTE));
				CausticaMod.LOGGER.info("Aftermath shader debug info written: {}", file.toAbsolutePath());
			}
		} catch (Throwable t) {
			CausticaMod.LOGGER.warn("Failed to store Aftermath shader debug info", t);
		}
	}

	/** Upcall handler: attach application state and recent GPU breadcrumbs to the crash dump. */
	private static void onCrashDumpDescription(MemorySegment addDescription, MemorySegment userData) {
		if (addDescription == null || addDescription.address() == 0L) {
			return;
		}
		try {
			MethodHandle add = linker.downcallHandle(addDescription,
					FunctionDescriptor.ofVoid(ValueLayout.JAVA_INT, ValueLayout.ADDRESS));
			try (Arena tmp = Arena.ofConfined()) {
				addDescription(add, tmp, DESC_KEY_APPLICATION_NAME, "Caustica (Minecraft 26.4.1)");
				addDescription(add, tmp, DESC_KEY_APPLICATION_VERSION, "0.1.0");
				addDescription(add, tmp, DESC_KEY_USER_DEFINED,
						"Device lost while: " + lastDeviceLostOperation);
				addDescription(add, tmp, DESC_KEY_USER_DEFINED + 1,
						"In-flight: " + VulkanDiagnostics.inFlightSummary());
				List<String> breadcrumbs = VulkanDiagnostics.recentBreadcrumbs(24);
				addDescription(add, tmp, DESC_KEY_USER_DEFINED + 2,
						"Recent GPU breadcrumbs:\n" + String.join("\n", breadcrumbs));
			}
		} catch (Throwable t) {
			CausticaMod.LOGGER.warn("Failed to populate Aftermath crash dump description", t);
		}
	}

	private static void addDescription(MethodHandle add, Arena arena, int key, String value) throws Throwable {
		MemorySegment text = arena.allocateFrom(value);
		add.invokeWithArguments(key, text);
	}

	private static MemorySegment upcall(String methodName, MethodType type, FunctionDescriptor descriptor)
			throws Throwable {
		MethodHandle target = MethodHandles.lookup().findStatic(AftermathRuntime.class, methodName, type);
		return linker.upcallStub(target, descriptor, arena);
	}

	private static MemorySegment require(SymbolLookup lookup, String name) {
		return lookup.find(name).orElseThrow(() -> new IllegalStateException(
				"Aftermath library missing symbol " + name));
	}

	private static boolean succeeded(int result) {
		return (result & RESULT_FAIL_MASK) != RESULT_FAIL;
	}

	private static String statusName(int status) {
		return switch (status) {
			case STATUS_NOT_STARTED -> "NotStarted";
			case STATUS_COLLECTING_DATA -> "CollectingData";
			case STATUS_COLLECTING_FAILED -> "CollectingDataFailed";
			case STATUS_INVOKING_CALLBACK -> "InvokingCallback";
			case STATUS_FINISHED -> "Finished";
			case STATUS_UNKNOWN -> "Unknown";
			default -> "Status(" + status + ")";
		};
	}

	private static Path resolveDumpDirectory() {
		try {
			return FabricLoader.getInstance().getGameDir();
		} catch (Throwable t) {
			return Path.of("").toAbsolutePath();
		}
	}

	private static Path resolveLibraryPath() throws IOException {
		String override = System.getProperty("caustica.aftermath.path");
		if (override == null || override.isBlank()) {
			override = System.getenv("CAUSTICA_AFTERMATH_PATH");
		}
		String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
		String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
		boolean x64 = arch.equals("x86_64") || arch.equals("amd64");
		String platformDir;
		String libName;
		if (os.contains("win") && x64) {
			platformDir = "windows-x64";
			libName = "GFSDK_Aftermath_Lib.x64.dll";
		} else if (os.contains("linux") && x64) {
			platformDir = "linux-x64";
			libName = "libGFSDK_Aftermath_Lib.x64.so";
		} else {
			throw new IllegalStateException("Nsight Aftermath is not supported on " + os + "/" + arch);
		}
		if (override != null && !override.isBlank()) {
			Path p = Path.of(override);
			if (Files.isDirectory(p)) {
				p = p.resolve(libName);
			}
			if (Files.isRegularFile(p)) {
				return p;
			}
			throw new IllegalStateException("Aftermath library override not found: " + p);
		}
		String resource = "/caustica/natives/" + platformDir + "/" + libName;
		try (InputStream in = AftermathRuntime.class.getResourceAsStream(resource)) {
			if (in == null) {
				throw new IllegalStateException("bundled Aftermath library missing from resources: " + resource);
			}
			byte[] bytes = in.readAllBytes();
			Path dir = FabricLoader.getInstance().getGameDir().resolve("caustica-aftermath");
			Files.createDirectories(dir);
			Path dst = dir.resolve(libName);
			if (!Files.isRegularFile(dst) || Files.size(dst) != bytes.length
					|| !java.util.Arrays.equals(Files.readAllBytes(dst), bytes)) {
				Files.write(dst, bytes);
			}
			return dst;
		}
	}
}
