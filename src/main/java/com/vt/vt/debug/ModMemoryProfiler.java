package com.vt.vt.debug;

import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.neoforged.fml.ModList;
import net.neoforged.fml.loading.FMLEnvironment;
import net.neoforged.fml.loading.moddiscovery.ModFileInfo;
import net.neoforged.neoforge.server.ServerLifecycleHooks;
import net.neoforged.neoforgespi.language.IModInfo;

import java.io.BufferedWriter;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.management.BufferPoolMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.MemoryUsage;
import java.lang.ref.Reference;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicReferenceArray;

public class ModMemoryProfiler {

    private final IdentityHashMap<Object, Boolean> visited = new IdentityHashMap<>(1 << 16);
    private final Map<String, Long> modTotalBytes = new HashMap<>();
    private final Map<String, List<FieldRecord>> modHeavyFields = new HashMap<>();

    private final Map<Class<?>, String> classToModCache = new IdentityHashMap<>();
    private final Map<Class<?>, Long> shallowSizeCache = new IdentityHashMap<>();
    private final Map<Class<?>, Field[]> refFieldsCache = new IdentityHashMap<>();
    private final Map<Class<?>, Optional<Field>> bufferAttFieldCache = new IdentityHashMap<>();

    private final Map<String, String> jarNameToModId = new HashMap<>();
    private final Set<String> knownModIds = new HashSet<>();

    // 偵測 ZGC 或 >=32GB Heap（皆停用 CompressedOops，指標寬度為 8 Bytes）
    private final boolean isUncompressedOops = ManagementFactory.getGarbageCollectorMXBeans()
            .stream().anyMatch(gc -> gc.getName().toLowerCase(Locale.ROOT).contains("zgc"))
            || ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getMax() >= 32L * 1024 * 1024 * 1024;
    private final int refSize = isUncompressedOops ? 8 : 4;
    private final long objHeaderSize = isUncompressedOops ? 16L : 12L;
    private final long arrHeaderSize = isUncompressedOops ? 24L : 16L;

    private long heapUsedBeforeScan = 0;
    private int scannedStaticClasses = 0;
    private int maxDepthReached = 0;
    private String staticScanError = "";

    private static final List<String> INFRA_PACKAGES = List.of(
            "java.", "javax.", "jdk.", "sun.", "com.sun.",
            "it.unimi.dsi.fastutil.", "com.google.common.", "com.google.gson.",
            "org.apache.", "org.joml.", "org.objectweb.asm.", "org.slf4j.",
            "io.netty.", "org.lwjgl.", "com.electronwill.nightconfig.",
            "cpw.mods.", "net.neoforged.bus.", "net.neoforged.coremod.",
            "org.spongepowered.asm.", "com.llamalad7.mixinextras.",
            "com.mojang.datafixers.", "com.mojang.brigadier.", "com.mojang.serialization."
    );

    public record FieldRecord(
            String modId,
            String referencePath,
            String fieldType,
            long retainedBytes,
            int elementCount,
            String contentPreview
    ) {}

    private static final class Frame {
        final Object obj;
        final String edgeName;
        final String declaredType;
        final String effectiveMod;
        long retainedSize;

        // 0=陣列, 1=AtomicReferenceArray, 2=Map, 3=Collection, 4=AtomicRef/Optional, 5=一般物件欄位, 6=終端葉節點
        final int mode;
        int index;
        int length;
        Field[] fields;
        Iterator<?> iterator;
        Object pendingMapVal;
        boolean singleDone;

        Frame(Object obj, String edgeName, String declaredType, String effectiveMod, long shallowSize, int mode) {
            this.obj = obj;
            this.edgeName = edgeName;
            this.declaredType = declaredType;
            this.effectiveMod = effectiveMod;
            this.retainedSize = shallowSize;
            this.mode = mode;
        }
    }

    public ModMemoryProfiler() {
        buildModMapping();
    }

    private void buildModMapping() {
        for (IModInfo mod : ModList.get().getMods()) {
            String modId = mod.getModId();
            knownModIds.add(modId);
            if (mod.getOwningFile() instanceof ModFileInfo fileInfo) {
                Path path = fileInfo.getFile().getFilePath();
                String fileName = path.getFileName().toString().toLowerCase(Locale.ROOT);
                jarNameToModId.put(fileName, modId);
            }
        }
    }

    private boolean isInfrastructure(String className) {
        for (String prefix : INFRA_PACKAGES) {
            if (className.startsWith(prefix)) return true;
        }
        return false;
    }

    private String resolveModId(Class<?> clazz) {
        if (clazz == null) return "infra";
        while (clazz.isArray()) {
            clazz = clazz.getComponentType();
        }
        if (clazz.isPrimitive()) return "infra";

        return classToModCache.computeIfAbsent(clazz, c -> {
            String name = c.getName();
            if (isInfrastructure(name)) return "infra";
            if (name.startsWith("net.minecraft.") || name.startsWith("com.mojang.")) return "minecraft";
            if (name.startsWith("net.neoforged.neoforge.") || name.startsWith("net.neoforged.fml.")) return "neoforge";

            Module mod = c.getModule();
            if (mod != null && mod.isNamed()) {
                String modName = mod.getName();
                if (knownModIds.contains(modName)) return modName;
            }

            try {
                if (c.getProtectionDomain() != null && c.getProtectionDomain().getCodeSource() != null) {
                    URL location = c.getProtectionDomain().getCodeSource().getLocation();
                    if (location != null) {
                        String raw = URLDecoder.decode(location.toString(), StandardCharsets.UTF_8);
                        int hashIdx = raw.indexOf('#');
                        if (hashIdx > 0) raw = raw.substring(0, hashIdx);
                        int bangIdx = raw.indexOf('!');
                        if (bangIdx > 0) raw = raw.substring(0, bangIdx);
                        int lastSlash = Math.max(raw.lastIndexOf('/'), raw.lastIndexOf('\\'));
                        if (lastSlash >= 0 && lastSlash + 1 < raw.length()) {
                            String jarName = raw.substring(lastSlash + 1).toLowerCase(Locale.ROOT);
                            String matched = jarNameToModId.get(jarName);
                            if (matched != null) return matched;
                        }
                    }
                }
            } catch (Exception ignored) {}

            String pkg = c.getPackageName();
            for (String id : knownModIds) {
                if (pkg.contains("." + id) || pkg.startsWith(id + ".")) return id;
            }
            return "unmapped_pkg (" + pkg + ")";
        });
    }

    public void dumpAll(Path outputFile, long minThresholdBytes) {
        visited.clear();
        modTotalBytes.clear();
        modHeavyFields.clear();
        heapUsedBeforeScan = 0;
        scannedStaticClasses = 0;
        maxDepthReached = 0;
        staticScanError = "";

        // 預先排除掃描器自身結構，避免計入報告
        visited.put(this, Boolean.TRUE);
        visited.put(visited, Boolean.TRUE);
        visited.put(modTotalBytes, Boolean.TRUE);
        visited.put(modHeavyFields, Boolean.TRUE);
        visited.put(classToModCache, Boolean.TRUE);
        visited.put(shallowSizeCache, Boolean.TRUE);
        visited.put(refFieldsCache, Boolean.TRUE);
        visited.put(bufferAttFieldCache, Boolean.TRUE);

        System.gc();
        try {
            Thread.sleep(80);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        System.gc();

        // 在掃描開始前記錄真實存活 Heap（排除掃描器本身的分配開銷）
        heapUsedBeforeScan = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();

        // 1. 優先走訪世界與渲染核心
        MinecraftServer server = ServerLifecycleHooks.getCurrentServer();
        if (server != null) {
            for (ServerLevel level : server.getAllLevels()) {
                String dimName = level.dimension().location().toString();
                traverseIterative(level, "ServerLevel[" + dimName + "]", "minecraft", minThresholdBytes);
            }
            traverseIterative(server, server.getClass().getSimpleName(), "minecraft", minThresholdBytes);
        }

        if (FMLEnvironment.dist.isClient()) {
            Object client = getClientInstanceSafely();
            if (client != null) {
                Object clientLevel = readFieldSafely(client, "level");
                if (clientLevel != null) {
                    traverseIterative(clientLevel, "Minecraft.level", "minecraft", minThresholdBytes);
                }
                Object levelRenderer = readFieldSafely(client, "levelRenderer");
                if (levelRenderer != null) {
                    traverseIterative(levelRenderer, "Minecraft.levelRenderer", "minecraft", minThresholdBytes);
                }
                traverseIterative(client, "Minecraft", "minecraft", minThresholdBytes);
            }
        }

        // 2. 掃描所有已載入類別的靜態欄位（透過 Unsafe -> IMPL_LOOKUP 繞過子層級 JPMS 模組封鎖）
        scanAllClassLoaderStatics(minThresholdBytes);

        // 3. 掃描所有存活執行緒（捕獲 ThreadLocal 快取）
        scanAllThreads(minThresholdBytes);

        writeReport(outputFile);
    }

    private Object getClientInstanceSafely() {
        try {
            Class<?> mcClass = Class.forName("net.minecraft.client.Minecraft");
            Method getInstance = mcClass.getMethod("getInstance");
            return getInstance.invoke(null);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private Object readFieldSafely(Object target, String fieldName) {
        try {
            Field f = target.getClass().getField(fieldName);
            return f.get(target);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private MethodHandles.Lookup getTrustedLookup() throws Throwable {
        Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
        Field theUnsafeField = unsafeClass.getDeclaredField("theUnsafe");
        theUnsafeField.setAccessible(true);
        Object unsafe = theUnsafeField.get(null);

        Field implLookupField = MethodHandles.Lookup.class.getDeclaredField("IMPL_LOOKUP");
        Method staticFieldBase = unsafeClass.getMethod("staticFieldBase", Field.class);
        Method staticFieldOffset = unsafeClass.getMethod("staticFieldOffset", Field.class);
        Method getObject = unsafeClass.getMethod("getObject", Object.class, long.class);

        Object base = staticFieldBase.invoke(unsafe, implLookupField);
        long offset = (long) staticFieldOffset.invoke(unsafe, implLookupField);
        return (MethodHandles.Lookup) getObject.invoke(unsafe, base, offset);
    }

    private void scanAllClassLoaderStatics(long threshold) {
        Set<ClassLoader> loaders = Collections.newSetFromMap(new IdentityHashMap<>());
        collectClassLoaderChain(Thread.currentThread().getContextClassLoader(), loaders);
        collectClassLoaderChain(this.getClass().getClassLoader(), loaders);
        collectClassLoaderChain(MinecraftServer.class.getClassLoader(), loaders);

        MethodHandle classesGetter;
        try {
            MethodHandles.Lookup trustedLookup = getTrustedLookup();
            classesGetter = trustedLookup.findGetter(ClassLoader.class, "classes", ArrayList.class);
        } catch (Throwable t) {
            staticScanError = t.getClass().getSimpleName() + ": " + t.getMessage();
            return;
        }

        for (ClassLoader loader : loaders) {
            try {
                Object rawClasses = classesGetter.invoke(loader);
                if (rawClasses instanceof Collection<?> col) {
                    List<Class<?>> snapshot;
                    synchronized (col) {
                        snapshot = new ArrayList<>(col.size());
                        for (Object o : col) {
                            if (o instanceof Class<?> c) {
                                snapshot.add(c);
                            }
                        }
                    }
                    for (Class<?> c : snapshot) {
                        scannedStaticClasses++;
                        String modId = resolveModId(c);
                        if (!modId.equals("infra")) {
                            scanStaticOfClass(c, modId, threshold);
                        }
                    }
                }
            } catch (Throwable t) {
                if (staticScanError.isEmpty()) {
                    staticScanError = t.getClass().getSimpleName() + ": " + t.getMessage();
                }
            }
        }
    }

    private void collectClassLoaderChain(ClassLoader cl, Set<ClassLoader> loaders) {
        while (cl != null && loaders.add(cl)) {
            cl = cl.getParent();
        }
    }

    private void scanStaticOfClass(Class<?> clazz, String modId, long threshold) {
        try {
            for (Field f : clazz.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers()) && !f.getType().isPrimitive()) {
                    try {
                        f.setAccessible(true);
                        Object val = f.get(null);
                        if (val != null) {
                            String rootName = "[STATIC] " + clazz.getName() + "." + f.getName();
                            traverseIterative(val, rootName, modId, threshold);
                        }
                    } catch (Throwable ignored) {}
                }
            }
        } catch (Throwable ignored) {}
    }

    private void scanAllThreads(long threshold) {
        try {
            for (Thread t : Thread.getAllStackTraces().keySet()) {
                if (t == null) continue;
                traverseIterative(t, "[THREAD:" + t.getName() + "]", "minecraft", threshold);
            }
        } catch (Throwable ignored) {}
    }

    /**
     * 非遞迴顯式堆疊 DFS：無深度上限、不截斷任何深層子樹、無 StackOverflow 風險
     */
    private void traverseIterative(Object rootObj, String rootLabel, String rootMod, long threshold) {
        Deque<Frame> stack = new ArrayDeque<>(512);
        Frame rootFrame = createFrameIfUnvisited(rootObj, rootLabel, rootObj.getClass().getName(), rootMod);
        if (rootFrame == null) return;
        stack.push(rootFrame);

        while (!stack.isEmpty()) {
            if (stack.size() > maxDepthReached) {
                maxDepthReached = stack.size();
            }

            Frame top = stack.peek();
            Object nextObj = null;
            String nextEdge = null;
            String nextDeclaredType = "";

            switch (top.mode) {
                case 0 -> { // 物件陣列
                    if (top.index < top.length) {
                        try {
                            nextObj = Array.get(top.obj, top.index++);
                            nextEdge = "[]";
                        } catch (ArrayIndexOutOfBoundsException | NullPointerException e) {
                            top.index = top.length;
                        }
                    }
                }
                case 1 -> { // AtomicReferenceArray
                    if (top.index < top.length) {
                        try {
                            nextObj = ((AtomicReferenceArray<?>) top.obj).get(top.index++);
                            nextEdge = "[]";
                        } catch (Throwable e) {
                            top.index = top.length;
                        }
                    }
                }
                case 2 -> { // Map
                    if (top.pendingMapVal != null) {
                        nextObj = top.pendingMapVal;
                        top.pendingMapVal = null;
                        nextEdge = ".val";
                    } else if (top.iterator != null) {
                        try {
                            if (top.iterator.hasNext()) {
                                Map.Entry<?, ?> entry = (Map.Entry<?, ?>) top.iterator.next();
                                nextObj = entry.getKey();
                                top.pendingMapVal = entry.getValue();
                                nextEdge = ".key";
                            } else {
                                top.iterator = null;
                            }
                        } catch (ConcurrentModificationException | NoSuchElementException | ArrayIndexOutOfBoundsException | NullPointerException e) {
                            top.iterator = null;
                        }
                    }
                }
                case 3 -> { // Collection
                    if (top.iterator != null) {
                        try {
                            if (top.iterator.hasNext()) {
                                nextObj = top.iterator.next();
                                nextEdge = ".elem";
                            } else {
                                top.iterator = null;
                            }
                        } catch (ConcurrentModificationException | NoSuchElementException | ArrayIndexOutOfBoundsException | NullPointerException e) {
                            top.iterator = null;
                        }
                    }
                }
                case 4 -> { // AtomicReference / Optional
                    if (!top.singleDone) {
                        top.singleDone = true;
                        try {
                            if (top.obj instanceof AtomicReference<?> ref) {
                                nextObj = ref.get();
                                nextEdge = ".value";
                            } else if (top.obj instanceof Optional<?> opt) {
                                nextObj = opt.orElse(null);
                                nextEdge = ".value";
                            }
                        } catch (Throwable ignored) {}
                    }
                }
                case 5 -> { // 一般物件欄位
                    while (top.index < top.fields.length) {
                        Field f = top.fields[top.index++];
                        try {
                            Object val = f.get(top.obj);
                            if (val != null) {
                                nextObj = val;
                                nextEdge = "." + f.getName();
                                nextDeclaredType = f.getType().getName();
                                break;
                            }
                        } catch (Throwable ignored) {}
                    }
                }
                default -> {}
            }

            if (nextEdge != null) {
                if (nextObj != null) {
                    Frame child = createFrameIfUnvisited(nextObj, nextEdge, nextDeclaredType, top.effectiveMod);
                    if (child != null) {
                        stack.push(child);
                    }
                }
                continue;
            }

            stack.pop();
            Frame parent = stack.peek();
            if (parent != null) {
                parent.retainedSize += top.retainedSize;
            }

            if (top.retainedSize >= threshold && isLeafDataHolder(top.obj)) {
                String valMod = resolveModId(top.obj.getClass());
                String reportMod = valMod.equals("infra")
                        ? (parent != null ? parent.effectiveMod : top.effectiveMod)
                        : valMod;
                String fullPath = buildPathFromStack(stack, top.edgeName);
                String typeStr = top.declaredType.isEmpty()
                        ? top.obj.getClass().getName()
                        : top.declaredType + " -> 實際: " + top.obj.getClass().getName();

                modHeavyFields.computeIfAbsent(reportMod, k -> new ArrayList<>())
                        .add(new FieldRecord(
                                reportMod,
                                fullPath,
                                typeStr,
                                top.retainedSize,
                                getCollectionSize(top.obj),
                                inspectContent(top.obj)
                        ));
            }
        }
    }

    private Frame createFrameIfUnvisited(Object obj, String edgeName, String declaredType, String parentMod) {
        if (obj == null) return null;
        if (obj instanceof Class<?> || obj instanceof ClassLoader || obj instanceof Module || obj instanceof Reference<?>) {
            return null;
        }
        if (visited.put(obj, Boolean.TRUE) != null) return null;

        Class<?> clazz = obj.getClass();
        String objMod = resolveModId(clazz);
        String effectiveMod = objMod.equals("infra") ? parentMod : objMod;

        long shallow = estimateTotalObjectSize(obj);
        modTotalBytes.merge(effectiveMod, shallow, Long::sum);

        int mode;
        if (obj instanceof Buffer || obj instanceof String) {
            mode = 6;
        } else if (clazz.isArray()) {
            mode = clazz.getComponentType().isPrimitive() ? 6 : 0;
        } else if (obj instanceof AtomicReferenceArray<?>) {
            mode = 1;
        } else if (obj instanceof Map<?, ?>) {
            mode = 2;
        } else if (obj instanceof Collection<?>) {
            mode = 3;
        } else if (obj instanceof AtomicReference<?> || obj instanceof Optional<?>) {
            mode = 4;
        } else {
            mode = 5;
        }

        Frame frame = new Frame(obj, edgeName, declaredType, effectiveMod, shallow, mode);
        switch (mode) {
            case 0 -> frame.length = Array.getLength(obj);
            case 1 -> frame.length = ((AtomicReferenceArray<?>) obj).length();
            case 2 -> {
                try {
                    frame.iterator = ((Map<?, ?>) obj).entrySet().iterator();
                } catch (Throwable ignored) {}
            }
            case 3 -> {
                try {
                    frame.iterator = ((Collection<?>) obj).iterator();
                } catch (Throwable ignored) {}
            }
            case 5 -> frame.fields = getReferenceFields(clazz);
            default -> {}
        }
        return frame;
    }

    private String buildPathFromStack(Deque<Frame> stack, String leafEdge) {
        StringBuilder sb = new StringBuilder();
        Iterator<Frame> it = stack.descendingIterator();
        while (it.hasNext()) {
            sb.append(it.next().edgeName);
        }
        sb.append(leafEdge);
        return sb.toString();
    }

    private Field[] getReferenceFields(Class<?> clazz) {
        return refFieldsCache.computeIfAbsent(clazz, c -> {
            List<Field> fields = new ArrayList<>();
            Class<?> curr = c;
            while (curr != null && curr != Object.class) {
                try {
                    for (Field f : curr.getDeclaredFields()) {
                        if (Modifier.isStatic(f.getModifiers()) || f.getType().isPrimitive()) continue;
                        try {
                            f.setAccessible(true);
                            fields.add(f);
                        } catch (Throwable ignored) {}
                    }
                } catch (Throwable ignored) {}
                curr = curr.getSuperclass();
            }
            return fields.toArray(new Field[0]);
        });
    }

    private boolean isLeafDataHolder(Object obj) {
        if (obj instanceof MinecraftServer || obj.getClass().getName().equals("net.minecraft.client.Minecraft")) {
            return false;
        }
        if (obj instanceof Map<?, ?> || obj instanceof Collection<?> || obj instanceof Buffer || obj instanceof AtomicReferenceArray<?>) {
            return true;
        }
        if (obj.getClass().isArray()) {
            return true;
        }
        return estimateTotalObjectSize(obj) >= 256;
    }

    private String inspectContent(Object obj) {
        StringBuilder sb = new StringBuilder();
        try {
            if (obj instanceof Buffer buf) {
                long byteCap = getBufferByteCapacity(buf);
                sb.append(buf.isDirect() ? "[Direct Off-Heap Buffer] " : "[Heap Buffer] ")
                  .append(isBufferView(buf) ? "(View/Slice) " : "")
                  .append("類型: ").append(buf.getClass().getSimpleName())
                  .append(" | 總容量: ").append(String.format("%.2f MB (%d Bytes)", byteCap / 1048576.0, byteCap))
                  .append(" | pos=").append(buf.position()).append(", limit=").append(buf.limit());
            } else if (obj instanceof AtomicReferenceArray<?> arr) {
                int len = arr.length();
                sb.append("AtomicReferenceArray[len=").append(len).append("] 非空樣本: ");
                int shown = 0;
                for (int i = 0; i < len && shown < 5; i++) {
                    Object item = arr.get(i);
                    if (item != null) {
                        sb.append("\n      -> [").append(i).append("] (").append(safeType(item)).append("): ").append(safeStr(item));
                        shown++;
                    }
                }
            } else if (obj instanceof Map<?, ?> map) {
                sb.append("Map[size=").append(map.size()).append("] 樣本: ");
                int i = 0;
                for (Map.Entry<?, ?> e : map.entrySet()) {
                    if (i++ >= 5) break;
                    sb.append("\n      -> Key(").append(safeType(e.getKey())).append("): ").append(safeStr(e.getKey()))
                      .append(" | Val(").append(safeType(e.getValue())).append("): ").append(safeStr(e.getValue()));
                }
            } else if (obj instanceof Collection<?> col) {
                sb.append("Collection[size=").append(col.size()).append("] 樣本: ");
                int i = 0;
                for (Object item : col) {
                    if (i++ >= 5) break;
                    sb.append("\n      -> [").append(i - 1).append("] (").append(safeType(item)).append("): ").append(safeStr(item));
                }
            } else if (obj.getClass().isArray()) {
                int len = Array.getLength(obj);
                sb.append("Array[len=").append(len).append("] 樣本: ");
                for (int i = 0; i < Math.min(len, 5); i++) {
                    Object item = Array.get(obj, i);
                    sb.append("\n      -> [").append(i).append("]: ").append(safeStr(item));
                }
            } else {
                sb.append("Object 欄位快照: ");
                int count = 0;
                for (Field f : getReferenceFields(obj.getClass())) {
                    if (count++ >= 6) break;
                    Object v = f.get(obj);
                    sb.append("\n      -> ").append(f.getName()).append(" (").append(f.getType().getSimpleName()).append(") = ").append(safeStr(v));
                }
            }
        } catch (Throwable t) {
            sb.append("[讀取內容異常或正在並發修改: ").append(t.getClass().getSimpleName()).append("]");
        }
        return sb.toString();
    }

    private int getCollectionSize(Object obj) {
        try {
            if (obj instanceof Map<?, ?> m) return m.size();
            if (obj instanceof Collection<?> c) return c.size();
            if (obj instanceof AtomicReferenceArray<?> a) return a.length();
            if (obj.getClass().isArray()) return Array.getLength(obj);
            if (obj instanceof Buffer b) return b.capacity();
        } catch (Throwable ignored) {}
        return -1;
    }

    private String safeType(Object o) {
        return o == null ? "null" : o.getClass().getSimpleName();
    }

    private String safeStr(Object o) {
        if (o == null) return "null";
        try {
            if (o instanceof Buffer b) {
                return (b.isDirect() ? "DirectBuffer" : "HeapBuffer") + "[cap=" + b.capacity() + "]";
            }
            if (o instanceof Map<?, ?> m) return "Map[size=" + m.size() + "]";
            if (o instanceof Collection<?> c) return "Collection[size=" + c.size() + "]";
            String s = o.toString();
            return s.length() > 120 ? s.substring(0, 120) + "..." : s;
        } catch (Throwable t) {
            return o.getClass().getName() + "@" + Integer.toHexString(System.identityHashCode(o));
        }
    }

    private long estimateTotalObjectSize(Object obj) {
        if (obj instanceof String s) {
            int len = s.length();
            boolean isUtf16 = false;
            int checkLen = Math.min(len, 64);
            for (int i = 0; i < checkLen; i++) {
                if (s.charAt(i) > 0xFF) {
                    isUtf16 = true;
                    break;
                }
            }
            long shell = align8(objHeaderSize + refSize + 6L);
            return shell + align8(arrHeaderSize + (long) len * (isUtf16 ? 2L : 1L));
        }

        long directBytes = 0;
        if (obj instanceof Buffer buf && buf.isDirect() && !isBufferView(buf)) {
            directBytes = getBufferByteCapacity(buf);
        }

        Class<?> clazz = obj.getClass();
        if (clazz.isArray()) {
            int len = Array.getLength(obj);
            Class<?> comp = clazz.getComponentType();
            int elemSize = refSize;
            if (comp == byte.class || comp == boolean.class) elemSize = 1;
            else if (comp == short.class || comp == char.class) elemSize = 2;
            else if (comp == int.class || comp == float.class) elemSize = 4;
            else if (comp == long.class || comp == double.class) elemSize = 8;
            return align8(arrHeaderSize + (long) len * elemSize) + directBytes;
        }

        if (obj instanceof AtomicReferenceArray<?> arr) {
            long shell = align8(objHeaderSize + refSize);
            return shell + align8(arrHeaderSize + (long) arr.length() * refSize);
        }

        return shallowSizeCache.computeIfAbsent(clazz, this::computeClassShallowSize) + directBytes;
    }

    private long computeClassShallowSize(Class<?> clazz) {
        long size = objHeaderSize;
        Class<?> curr = clazz;
        while (curr != null && curr != Object.class) {
            try {
                for (Field f : curr.getDeclaredFields()) {
                    if (Modifier.isStatic(f.getModifiers())) continue;
                    Class<?> t = f.getType();
                    if (t == byte.class || t == boolean.class) size += 1;
                    else if (t == short.class || t == char.class) size += 2;
                    else if (t == int.class || t == float.class) size += 4;
                    else if (t == long.class || t == double.class) size += 8;
                    else size += refSize;
                }
            } catch (Throwable ignored) {}
            curr = curr.getSuperclass();
        }
        return align8(size);
    }

    private boolean isBufferView(Buffer buf) {
        Optional<Field> attField = bufferAttFieldCache.computeIfAbsent(buf.getClass(), c -> {
            Class<?> curr = c;
            while (curr != null && curr != Object.class) {
                try {
                    Field f = curr.getDeclaredField("att");
                    f.setAccessible(true);
                    return Optional.of(f);
                } catch (NoSuchFieldException e) {
                    curr = curr.getSuperclass();
                } catch (Throwable ignored) {
                    return Optional.empty();
                }
            }
            return Optional.empty();
        });
        if (attField.isPresent()) {
            try {
                return attField.get().get(buf) != null;
            } catch (Throwable ignored) {}
        }
        return false;
    }

    private long getBufferByteCapacity(Buffer buf) {
        long cap = buf.capacity();
        if (buf instanceof ByteBuffer) return cap;
        if (buf instanceof ShortBuffer || buf instanceof CharBuffer) return cap * 2L;
        if (buf instanceof IntBuffer || buf instanceof FloatBuffer) return cap * 4L;
        if (buf instanceof LongBuffer || buf instanceof DoubleBuffer) return cap * 8L;
        return cap;
    }

    private long align8(long size) {
        return (size + 7) & ~7L;
    }

    private void writeReport(Path outputFile) {
        try {
            if (outputFile.getParent() != null) {
                Files.createDirectories(outputFile.getParent());
            }
            try (BufferedWriter writer = Files.newBufferedWriter(outputFile, StandardCharsets.UTF_8)) {
                writer.write("================ VT 模組記憶體深度分析報告 (含 Heap 與 Direct Memory) ================\n\n");

                MemoryMXBean memBean = ManagementFactory.getMemoryMXBean();
                MemoryUsage heapAfter = memBean.getHeapMemoryUsage();
                MemoryUsage nonHeap = memBean.getNonHeapMemoryUsage();
                long grandTotal = modTotalBytes.values().stream().mapToLong(Long::longValue).sum();

                writer.write("【零、JVM 系統記憶體真實總帳 (對照工作管理員用)】\n");
                writer.write(String.format("  掃描前真實 Heap: 使用中 %.2f MB (排除掃描器自身開銷)\n",
                        heapUsedBeforeScan / 1048576.0));
                writer.write(String.format("  掃描後 JVM Heap: 使用中 %.2f MB / 已向系統申請(Committed) %.2f MB / 上限 %.2f MB\n",
                        heapAfter.getUsed() / 1048576.0, heapAfter.getCommitted() / 1048576.0, heapAfter.getMax() / 1048576.0));
                writer.write(String.format("  JVM Non-Heap   : 使用中 %.2f MB / 已申請 %.2f MB (Metaspace / CodeCache)\n",
                        nonHeap.getUsed() / 1048576.0, nonHeap.getCommitted() / 1048576.0));
                for (BufferPoolMXBean pool : ManagementFactory.getPlatformMXBeans(BufferPoolMXBean.class)) {
                    writer.write(String.format("  NIO %-11s: 使用中 %.2f MB (數量: %,d)\n",
                            pool.getName(), pool.getMemoryUsed() / 1048576.0, pool.getCount()));
                }
                writer.write(String.format("  物件圖掃描     : 總計 %.2f MB (共掃描 %,d 個獨立物件 | 最大深度: %d 層 | 指標寬度: %d Bytes)\n",
                        grandTotal / 1048576.0, visited.size(), maxDepthReached, refSize));
                writer.write(String.format("  靜態快取掃描   : %s (已檢查 %,d 個已載入類別)%s\n",
                        scannedStaticClasses > 0 ? "已成功啟用" : "未生效",
                        scannedStaticClasses,
                        staticScanError.isEmpty() ? "" : " | 原因: " + staticScanError));
                writer.write("  ※ 請以「掃描前真實 Heap」對照「物件圖掃描總計」。\n\n");

                writer.write("【一、各模組總記憶體佔用排行】\n");
                modTotalBytes.entrySet().stream()
                        .sorted(Map.Entry.<String, Long>comparingByValue().reversed())
                        .forEach(e -> {
                            try {
                                writer.write(String.format("  %-35s : %9.2f MB\n", e.getKey(), e.getValue() / 1048576.0));
                            } catch (Exception ignored) {}
                        });

                writer.write("\n【二、高耗能終端容器明細與完整引用鏈抓包】\n");
                for (Map.Entry<String, List<FieldRecord>> entry : modHeavyFields.entrySet()) {
                    if (entry.getValue().isEmpty()) continue;
                    writer.write("\n>>> 模組: " + entry.getKey() + " <<<\n");
                    entry.getValue().stream()
                            .sorted(Comparator.comparingLong(FieldRecord::retainedBytes).reversed())
                            .forEach(rec -> {
                                try {
                                    writer.write(String.format(
                                            "  [%.2f MB] 引用鏈: %s\n    變數型別: %s | 元素/容量數: %d\n    內容抓包: %s\n\n",
                                            rec.retainedBytes() / 1048576.0,
                                            rec.referencePath(),
                                            rec.fieldType(),
                                            rec.elementCount(),
                                            rec.contentPreview()
                                    ));
                                } catch (Exception ignored) {}
                            });
                }
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
    }
}