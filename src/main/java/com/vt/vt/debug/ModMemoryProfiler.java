package com.vt.vt.debug;

import net.minecraft.client.Minecraft;
import net.minecraft.server.MinecraftServer;
import net.neoforged.fml.ModList;
import net.neoforged.fml.loading.moddiscovery.ModFileInfo;
import net.neoforged.neoforge.server.ServerLifecycleHooks;
import net.neoforged.neoforgespi.language.IModInfo;

import java.io.BufferedWriter;
import java.io.FileWriter;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;

public class ModMemoryProfiler {

    // 初始容量調整為 65536 (1 << 16)，按需動態擴容，避免記憶體吃緊時觸發自身分配尖峰
    private final IdentityHashMap<Object, Boolean> visited = new IdentityHashMap<>(1 << 16);
    private final Map<String, Long> modTotalBytes = new HashMap<>();
    private final Map<String, List<FieldRecord>> modHeavyFields = new HashMap<>();
    private final Map<Class<?>, String> classToModCache = new IdentityHashMap<>();
    private final Map<String, String> jarNameToModId = new HashMap<>();
    private final Set<String> knownModIds = new HashSet<>();

    // 基礎設施與容器函式庫（自身不算業務模組，記憶體歸屬給持有它們的宿主模組）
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
            if (isInfrastructure(name)) {
                return "infra";
            }
            if (name.startsWith("net.minecraft.") || name.startsWith("com.mojang.")) {
                return "minecraft";
            }
            if (name.startsWith("net.neoforged.neoforge.") || name.startsWith("net.neoforged.fml.")) {
                return "neoforge";
            }

            Module mod = c.getModule();
            if (mod != null && mod.isNamed()) {
                String modName = mod.getName();
                if (knownModIds.contains(modName)) {
                    return modName;
                }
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
                            if (matched != null) {
                                return matched;
                            }
                        }
                    }
                }
            } catch (Exception ignored) {}

            String pkg = c.getPackageName();
            for (String id : knownModIds) {
                if (pkg.contains("." + id) || pkg.startsWith(id + ".")) {
                    return id;
                }
            }
            return "unmapped_pkg (" + pkg + ")";
        });
    }

    public void dumpAll(Path outputFile, long minThresholdBytes) {
        visited.clear();
        modTotalBytes.clear();
        modHeavyFields.clear();

        // 掃描前觸發兩次完整 GC，排除可回收的短命垃圾物件，確保抓取的是真實存活記憶體
        System.gc();
        try {
            Thread.sleep(80);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        System.gc();

        // 1. 優先走訪原版核心 Root，確保原版世界、註冊表、Netty 通道先被正確歸類到 minecraft / neoforge
        List<Object> roots = new ArrayList<>();
        if (ServerLifecycleHooks.getCurrentServer() != null) {
            roots.add(ServerLifecycleHooks.getCurrentServer());
        }
        try {
            if (Minecraft.getInstance() != null) {
                roots.add(Minecraft.getInstance());
            }
        } catch (Throwable ignored) {}

        for (Object root : roots) {
            String rootMod = resolveModId(root.getClass());
            if (rootMod.equals("infra")) rootMod = "minecraft";
            traverse(root, root.getClass().getSimpleName(), rootMod, minThresholdBytes, 0);
        }

        // 2. 再掃描所有已載入類別的靜態欄位（捕獲各模組私有的 static 快取與全域表）
        scanAllClassLoaderStatics(minThresholdBytes);

        writeReport(outputFile);
    }

    private void scanAllClassLoaderStatics(long threshold) {
        Set<ClassLoader> loaders = Collections.newSetFromMap(new IdentityHashMap<>());
        ClassLoader cl = Thread.currentThread().getContextClassLoader();
        while (cl != null) {
            loaders.add(cl);
            cl = cl.getParent();
        }
        loaders.add(this.getClass().getClassLoader());

        for (ClassLoader loader : loaders) {
            try {
                Class<?> clClass = loader.getClass();
                while (clClass != null && clClass != ClassLoader.class) {
                    clClass = clClass.getSuperclass();
                }
                if (clClass != null) {
                    Field classesField = clClass.getDeclaredField("classes");
                    classesField.setAccessible(true);
                    @SuppressWarnings("unchecked")
                    Vector<Class<?>> loadedClasses = (Vector<Class<?>>) classesField.get(loader);
                    for (Class<?> c : new ArrayList<>(loadedClasses)) {
                        String modId = resolveModId(c);
                        if (!modId.equals("infra")) {
                            scanStaticOfClass(c, modId, threshold);
                        }
                    }
                }
            } catch (Throwable ignored) {}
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
                            String path = "[STATIC] " + clazz.getName() + "." + f.getName();
                            long childSize = traverse(val, path, modId, threshold, 0);
                            if (childSize >= threshold && isLeafDataHolder(val)) {
                                modHeavyFields.computeIfAbsent(modId, k -> new ArrayList<>())
                                        .add(new FieldRecord(
                                                modId,
                                                path,
                                                f.getType().getName() + " -> 實際: " + val.getClass().getName(),
                                                childSize,
                                                getCollectionSize(val),
                                                inspectContent(val)
                                        ));
                            }
                        }
                    } catch (Throwable ignored) {}
                }
            }
        } catch (Throwable ignored) {}
    }

    private long traverse(Object obj, String refPath, String currentModId, long threshold, int depth) {
        if (obj == null || depth > 45) return 0;
        if (visited.put(obj, Boolean.TRUE) != null) return 0;

        Class<?> clazz = obj.getClass();
        String objMod = resolveModId(clazz);
        String effectiveMod = objMod.equals("infra") ? currentModId : objMod;

        long size = estimateTotalObjectSize(obj);

        if (clazz.isArray()) {
            try {
                int len = Array.getLength(obj);
                if (!clazz.getComponentType().isPrimitive()) {
                    for (int i = 0; i < len; i++) {
                        Object elem = Array.get(obj, i);
                        size += traverse(elem, refPath + "[]", effectiveMod, threshold, depth + 1);
                    }
                }
            } catch (ArrayIndexOutOfBoundsException | NullPointerException ignored) {
                // 背景執行緒正在修改陣列，安全略過殘餘元素
            }
        } else if (obj instanceof Map<?, ?> map) {
            try {
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    size += traverse(entry.getKey(), refPath + ".key", effectiveMod, threshold, depth + 1);
                    size += traverse(entry.getValue(), refPath + ".val", effectiveMod, threshold, depth + 1);
                }
            } catch (ConcurrentModificationException | ArrayIndexOutOfBoundsException | NullPointerException ignored) {
                // 背景執行緒正在增刪 Map 元素，安全略過避免整份報告中斷
            }
        } else if (obj instanceof Collection<?> col) {
            try {
                for (Object elem : col) {
                    size += traverse(elem, refPath + ".elem", effectiveMod, threshold, depth + 1);
                }
            } catch (ConcurrentModificationException | ArrayIndexOutOfBoundsException | NullPointerException ignored) {
                // 背景執行緒正在增刪 Collection 元素，安全略過
            }
        } else if (!(obj instanceof Buffer)) {
            Class<?> curr = clazz;
            while (curr != null && curr != Object.class) {
                for (Field f : curr.getDeclaredFields()) {
                    if (Modifier.isStatic(f.getModifiers()) || f.getType().isPrimitive()) continue;
                    try {
                        f.setAccessible(true);
                        Object fieldVal = f.get(obj);
                        if (fieldVal != null) {
                            String nextPath = refPath + "." + f.getName();
                            long childSize = traverse(fieldVal, nextPath, effectiveMod, threshold, depth + 1);
                            size += childSize;

                            if (childSize >= threshold && isLeafDataHolder(fieldVal)) {
                                String valMod = resolveModId(fieldVal.getClass());
                                String reportMod = valMod.equals("infra") ? effectiveMod : valMod;

                                modHeavyFields.computeIfAbsent(reportMod, k -> new ArrayList<>())
                                        .add(new FieldRecord(
                                                reportMod,
                                                nextPath,
                                                f.getType().getName() + " -> 實際: " + fieldVal.getClass().getName(),
                                                childSize,
                                                getCollectionSize(fieldVal),
                                                inspectContent(fieldVal)
                                        ));
                            }
                        }
                    } catch (Throwable ignored) {}
                }
                curr = curr.getSuperclass();
            }
        }

        modTotalBytes.merge(effectiveMod, size, Long::sum);
        return size;
    }

    private boolean isLeafDataHolder(Object obj) {
        if (obj instanceof Minecraft || obj instanceof MinecraftServer) {
            return false;
        }
        if (obj instanceof Map<?, ?> || obj instanceof Collection<?> || obj instanceof Buffer) {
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
                  .append("類型: ").append(buf.getClass().getSimpleName())
                  .append(" | 總容量: ").append(String.format("%.2f MB (%d Bytes)", byteCap / (1024.0 * 1024.0), byteCap))
                  .append(" | pos=").append(buf.position()).append(", limit=").append(buf.limit());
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
                for (Field f : obj.getClass().getDeclaredFields()) {
                    if (Modifier.isStatic(f.getModifiers())) continue;
                    if (count++ >= 6) break;
                    f.setAccessible(true);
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
        if (o instanceof Buffer b) {
            return (b.isDirect() ? "DirectBuffer" : "HeapBuffer") + "[cap=" + b.capacity() + "]";
        }
        if (o instanceof Map<?, ?> m) {
            return "Map[size=" + m.size() + "]";
        }
        if (o instanceof Collection<?> c) {
            return "Collection[size=" + c.size() + "]";
        }
        String s;
        try {
            s = o.toString();
        } catch (Throwable t) {
            s = o.getClass().getName() + "@" + Integer.toHexString(System.identityHashCode(o));
        }
        return s.length() > 120 ? s.substring(0, 120) + "..." : s;
    }

    private long estimateTotalObjectSize(Object obj) {
        long directBytes = 0;
        if (obj instanceof Buffer buf && buf.isDirect()) {
            directBytes = getBufferByteCapacity(buf);
        }

        Class<?> clazz = obj.getClass();
        if (clazz.isArray()) {
            int len = Array.getLength(obj);
            Class<?> comp = clazz.getComponentType();
            int elemSize = 4;
            if (comp == byte.class || comp == boolean.class) elemSize = 1;
            else if (comp == short.class || comp == char.class) elemSize = 2;
            else if (comp == long.class || comp == double.class) elemSize = 8;
            return align8(16L + (long) len * elemSize) + directBytes;
        }

        long size = 12;
        Class<?> curr = clazz;
        while (curr != null && curr != Object.class) {
            for (Field f : curr.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                Class<?> t = f.getType();
                if (t == byte.class || t == boolean.class) size += 1;
                else if (t == short.class || t == char.class) size += 2;
                else if (t == long.class || t == double.class) size += 8;
                else size += 4;
            }
            curr = curr.getSuperclass();
        }
        return align8(size) + directBytes;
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
        try (BufferedWriter writer = new BufferedWriter(new FileWriter(outputFile.toFile()))) {
            writer.write("================ VT 模組記憶體深度分析報告 (含 Heap 與 Direct Memory) ================\n\n");

            writer.write("【一、各模組總記憶體佔用排行】\n");
            modTotalBytes.entrySet().stream()
                    .sorted(Map.Entry.<String, Long>comparingByValue().reversed())
                    .forEach(e -> {
                        try {
                            writer.write(String.format("  %-35s : %9.2f MB\n", e.getKey(), e.getValue() / (1024.0 * 1024.0)));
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
                                        rec.retainedBytes() / (1024.0 * 1024.0),
                                        rec.referencePath(),
                                        rec.fieldType(),
                                        rec.elementCount(),
                                        rec.contentPreview()
                                ));
                            } catch (Exception ignored) {}
                        });
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
    }
}