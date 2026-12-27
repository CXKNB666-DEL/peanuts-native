package dev.peanuts.mods;

import android.content.Context;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.List;

/**
 * Play-time wiring for {@link ModStore} (DESIGN-MODS.md "Launch hook"/"Cheats"): called from {@code GameActivity.start()}'s env assembly, once per
 * launch, to turn the enabled mods into the two env lines the host already understands — no new host mechanism, both already exist and are tested
 * (engine/host/tests/t_fs.c "base + overlay" for the overlay; engine/host/hle_cheats.c's own build-ID scan for cheats):
 * <ul>
 * <li>{@code DM_ROMFS_OVERLAY=<dir1>:<dir2>:...} — hle_fs.c:222-223 reads it once per {@code rom} mount; {@code rom_overlay_path} (hle_fs.c:375-388)
 *     checks the roots in that order and the <b>first one that has the file wins</b>; {@code dir_snapshot} (hle_fs.c:1289-1326) unions every root's
 *     directory listing so files the mods don't touch still show from the base RomFS. No copying: the directories are read live, so this is cheap
 *     even for a multi-GB romfs mod.</li>
 * <li>{@code DM_CHEATS=<folder>} — hle_cheats.c scans one flat folder (plus its {@code atmosphere/contents/<tid>/cheats} tree) for
 *     {@code <build id>.txt} by name; only one folder is ever read, so two enabled mods' cheats are staged (copied, not symlinked — shared storage
 *     refuses symlinks, the same FUSE limit {@code GameActivity}'s own DLC-link comment notes) into one folder under the app's own files, first
 *     enabled mod's file winning a same-named collision.</li>
 * </ul>
 * Only "files"-kind content (romfs, cheats) is ever wired here. A "code" mod's exefs/exefs_patches never reach the normal build's process at
 * all — {@link ModStore#needsBuild} is what the Mods section (dev.peanuts.settings.ModsSection) reads to offer "Build with mods" instead of pretending the code ran.
 */
public final class ModRuntime {
    private ModRuntime() {}

    /** A game's mods folder: <game home>/mods, beside its .nup (owner, 2026-11-13: mods next to the game's build): <build folder>/<title ID>/mods for a
     *  game in a build folder, <game folder>/<Name>/mods beside the .nup and <title ID>-work otherwise */
    public static File modsRoot(File gameHome) { return new File(gameHome, "mods"); }

    /** Pure home selection for {@link #home}: uses {@code NspDirect.gameHome(builtGame)} when the built game exists or is a picked-.nup stand-in
     *  (whose path is never created on disk by design, PickedNup/PickedPath), matching GameActivity, MainActivity, CheatsBridge and LocalStart */
    static File resolveHome(File builtGame, boolean pickedStandIn, File buildGameDir, File plannedHome) {
        if (builtGame != null && (builtGame.exists() || pickedStandIn)) return dev.peanuts.build.NspDirect.gameHome(builtGame);
        return buildGameDir != null ? buildGameDir : plannedHome;
    }

    /** The game home its mods go in: the built game's folder (the .nup's, or a dump folder itself); before the first build, where the build will put
     *  it: the build folder's <title ID> when one is set, else the planned folder beside the dump (LibraryScanner.Title.home) */
    public static File home(Context c, String titleId, File builtGame, File plannedHome) {
        File buildGameDir = dev.peanuts.PeanutsPrefs.buildGameDir(c, titleId);
        boolean picked = pickedStandIn(c, builtGame);
        File home = resolveHome(builtGame, picked, buildGameDir, plannedHome);
        if (picked && buildGameDir != null) adoptMods(buildGameDir, home);
        return home;
    }

    /**
     * Before #2636 the Mods page of a .nup picked in place kept its mods in the build folder's &lt;title ID&gt; (without a build folder, in packs/, which all such
     * games shared: those stay, as nothing there says whose they are). The build folder's is this title's alone, so its mods move to the game's home, where its
     * start reads them: once, while the home has none and no game of its own lives beside them. A rename, so the same volume only; else they stay. Whether they moved
     */
    static boolean adoptMods(File from, File home) {
        File old = modsRoot(from), now = modsRoot(home);
        if (from.equals(home) || now.exists() || !old.isDirectory()) return false;
        File[] games = from.listFiles(f -> f.getName().toLowerCase(java.util.Locale.ROOT).endsWith(".nup") || dev.peanuts.build.NspDirect.isDirect(f));
        if (games == null || games.length > 0) return false;   // a game built there owns these mods
        return (home.isDirectory() || home.mkdirs()) && old.renameTo(now);
    }

    /** {@code PickedNup.is(Context, File)} by reflection: true for a .nup picked in place, whose stand-in path never exists on disk (PickedPath) */
    private static boolean pickedStandIn(Context c, File f) {
        if (c == null || f == null) return false;
        try {
            Class<?> k = Class.forName("dev.peanuts.app.PickedNup");
            java.lang.reflect.Method is = k.getDeclaredMethod("is", Context.class, File.class);
            is.setAccessible(true);
            return Boolean.TRUE.equals(is.invoke(null, c, f));
        } catch (Throwable t) { return false; }
    }

    /** The mods currently installed for this title, highest priority (wins first) first. A port between two versions of its mod kit is finished before anything reads
     *  it, and is no mod while it cannot be ({@link PortInstall#settle}) */
    public static List<ModStore.Mod> mods(File gameHome, String titleId) {
        if (gameHome == null) return new java.util.ArrayList<>();
        List<ModStore.Mod> l = ModStore.list(modsRoot(gameHome), titleId);
        boolean changed = false;
        for (ModStore.Mod m : l) changed |= PortInstall.settle(m.dir);
        if (changed) l = ModStore.list(modsRoot(gameHome), titleId);
        l.removeIf(m -> PortInstall.pending(m.dir));
        return l;
    }

    /**
     * The {@code DM_ROMFS_OVERLAY} line to add to the launch env, or null when there is nothing for this method to add (no enabled mod ships a romfs
     * and there is no scene overlay either — the caller's existing scene-overlay line, if any, is then left exactly as it was).
     * <p>
     * Order: enabled mods first, in their list order (list order IS priority — {@link ModStore#list}'s {@code order} field), then the 3D-scene
     * overlay last (lowest priority) when one is active, since a mod intentionally replacing a file should win over a scene/resolution overlay that
     * only exists to serve a higher-resolution variant of the same file. This line is added to the env list after the scene code's own
     * {@code DM_ROMFS_OVERLAY} line, so it wins (the host's env is built with {@code setenv(..., overwrite=1)}; the last line for a given key wins —
     * see the scene code's own comment, "a DM_ROMFS_OVERLAY line of the user's comes later and wins").
     */
    public static String romfsOverlayEnv(Context c, File gameHome, String titleId, File sceneOverlayDirOrNull) { return romfsOverlayEnv(c, gameHome, titleId, sceneOverlayDirOrNull, null); }

    /**
     * The mods this start takes files and cheats from (ModStore.contributing): packDir is the pack being started, and a code mod counts only when that is
     * the build made for the code mods that are on (ModStore.playsVariant). With the game's own pack (their build missing, not ready, refused by the
     * launcher, still running), or without a pack to tell by (null), a code mod gives nothing: its files on the game's own code crashed the game
     */
    static List<ModStore.Mod> forStart(File gameHome, String titleId, File packDir) {
        List<ModStore.Mod> mods = mods(gameHome, titleId);
        return ModStore.contributing(mods, ModStore.playsVariant(titleId, ModStore.enabledCodeMods(mods), packDir));
    }

    /** The enabled mods' romfs folders for a start of packDir, first wins: what a frame rate variant's own files are merged with (VariantMerge) */
    public static List<File> romfsDirs(File gameHome, String titleId, File packDir) { return ModStore.enabledRomfsDirs(forStart(gameHome, titleId, packDir)); }

    /** As above for a start of packDir (GameActivity.start's pack folder): see {@link #forStart} */
    public static String romfsOverlayEnv(Context c, File gameHome, String titleId, File sceneOverlayDirOrNull, File packDir) {
        List<File> dirs = ModStore.enabledRomfsDirs(forStart(gameHome, titleId, packDir));
        if (dirs.isEmpty() && sceneOverlayDirOrNull == null) return null;
        StringBuilder b = new StringBuilder();
        for (File d : dirs) { if (b.length() > 0) b.append(':'); b.append(d.getPath()); }
        if (sceneOverlayDirOrNull != null) { if (b.length() > 0) b.append(':'); b.append(sceneOverlayDirOrNull.getPath()); }
        return "DM_ROMFS_OVERLAY=" + b;
    }

    /** The mods a start of packDir takes files from whose own shaders are not translated for this shader version yet (ModShaders.todo), first mod first */
    public static List<ModStore.Mod> shadersTodo(File gameHome, String titleId, File packDir, String chain) { return ModShaders.todo(forStart(gameHome, titleId, packDir), chain); }

    /** The {@code DM_VK_SHLIB_MODS} line for a start of packDir: the own shaders of the mods it takes files from (ModShaders.envLine); null when none has any */
    public static String shadersEnv(File gameHome, String titleId, File packDir, String chain) { return ModShaders.envLine(forStart(gameHome, titleId, packDir), chain); }

    /** The {@code DM_AOC_OVERLAY_<index>} lines for a start of packDir: each add-on's files from the mods of this start ({@link #forStart}), first mod first
     *  (hle_fs.c MountAddOnContent reads them before the add-on's own, #633); empty when no mod has files for an add-on */
    public static List<String> addOnOverlayEnv(File gameHome, String titleId, File packDir) {
        List<String> out = new java.util.ArrayList<>();
        for (java.util.Map.Entry<Integer, List<File>> e : ModStore.enabledAddOnRomfsDirs(forStart(gameHome, titleId, packDir)).entrySet()) {
            StringBuilder b = new StringBuilder();
            for (File d : e.getValue()) { if (b.length() > 0) b.append(':'); b.append(d.getPath()); }
            out.add("DM_AOC_OVERLAY_" + e.getKey() + "=" + b);
        }
        return out;
    }

    /** The SD card's lines for a start of packDir: DM_SDCARD, the game's own {@code sdcard} folder beside its mods (the game's writes), and DM_SDCARD_OVERLAY, the SD card
     *  files of the mods of this start ({@link #forStart}), first mod first, read before it (hle_fs.c MountSdCard). The folder is made when the game mounts the card */
    public static List<String> sdcardEnv(File gameHome, String titleId, File packDir) {
        List<String> out = new java.util.ArrayList<>();
        if (gameHome == null) return out;
        File sdRoot = new File(gameHome, "sdcard");
        out.add("DM_SDCARD=" + sdRoot.getPath());
        List<File> overlays = ModStore.enabledSdcardDirs(forStart(gameHome, titleId, packDir));
        if ("01006A800016E000".equalsIgnoreCase(titleId) && !overlays.isEmpty()) syncArcropolisPresets(sdRoot, overlays);
        StringBuilder b = new StringBuilder();
        for (File d : overlays) { if (b.length() > 0) b.append(':'); b.append(d.getPath()); }
        if (b.length() > 0) out.add("DM_SDCARD_OVERLAY=" + b);
        return out;
    }

    /**
     * ARCropolis 4.1.4 keeps an exact-case Hash40 whitelist in {@code sd:/ultimate/arcropolis/config/<uid1>/<uid2>/presets}, leaving any newly added
     * {@code ultimate/mods/<Folder>} disabled by default once {@code presets} exists. When a player installs and enables a new SSBU mod in Peanuts,
     * auto-add its Hash40 once (tracked in {@code peanuts_seen_mods.txt}) so it takes effect on the first launch while still honoring later manual
     * toggles in ARCropolis's in-game Mod Manager.
     */
    private static void syncArcropolisPresets(File sdRoot, List<File> overlays) {
        try {
            java.util.LinkedHashSet<String> activeHashes = new java.util.LinkedHashSet<>();
            java.util.List<File> roots = new java.util.ArrayList<>(overlays);
            roots.add(sdRoot);
            for (File r : roots) {
                File modsDir = new File(new File(r, "ultimate"), "mods");
                File[] dirs = modsDir.listFiles(File::isDirectory);
                if (dirs == null) continue;
                for (File d : dirs) {
                    if (d.getName().startsWith(".")) continue;
                    byte[] utf8 = ("sd:/ultimate/mods/" + d.getName()).getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    java.util.zip.CRC32 crc = new java.util.zip.CRC32();
                    crc.update(utf8);
                    long h40 = (((long) utf8.length) << 32) | (crc.getValue() & 0xFFFFFFFFL);
                    activeHashes.add(Long.toUnsignedString(h40));
                }
            }
            if (activeHashes.isEmpty()) return;
            File arcRoot = new File(new File(sdRoot, "ultimate"), "arcropolis");
            File cfgRoot = new File(arcRoot, "config");
            if (!cfgRoot.isDirectory()) return;
            File seenFile = new File(arcRoot, "peanuts_seen_mods.txt");
            java.util.LinkedHashSet<String> seen = new java.util.LinkedHashSet<>();
            if (seenFile.isFile()) {
                for (String l : Files.readAllLines(seenFile.toPath(), java.nio.charset.StandardCharsets.UTF_8)) {
                    String t = l.trim();
                    if (!t.isEmpty()) seen.add(t);
                }
            }
            java.util.List<String> fresh = new java.util.ArrayList<>();
            for (String h : activeHashes) if (!seen.contains(h)) fresh.add(h);
            if (fresh.isEmpty()) return;
            boolean updated = false;
            File[] uid1s = cfgRoot.listFiles(File::isDirectory);
            if (uid1s != null) for (File u1 : uid1s) {
                File[] uid2s = u1.listFiles(File::isDirectory);
                if (uid2s == null) continue;
                for (File u2 : uid2s) {
                    File presets = new File(u2, "presets");
                    if (!presets.isFile()) continue;
                    String raw = new String(Files.readAllBytes(presets.toPath()), java.nio.charset.StandardCharsets.UTF_8);
                    java.util.LinkedHashSet<String> entries = new java.util.LinkedHashSet<>();
                    java.util.regex.Matcher m = java.util.regex.Pattern.compile("\\d+").matcher(raw);
                    while (m.find()) entries.add(m.group());
                    int before = entries.size();
                    entries.addAll(fresh);
                    if (entries.size() != before) {
                        String json = "[" + String.join(",", entries) + "]";
                        File tmp = new File(u2, "presets.tmp");
                        Files.write(tmp.toPath(), json.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                        Files.move(tmp.toPath(), presets.toPath(), StandardCopyOption.REPLACE_EXISTING);
                    }
                    updated = true;
                }
            }
            if (updated) {
                seen.addAll(fresh);
                File tmp = new File(arcRoot, "peanuts_seen_mods.tmp");
                Files.write(tmp.toPath(), (String.join("\n", seen) + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
                Files.move(tmp.toPath(), seenFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
                File cacheRoot = new File(arcRoot, "cache");
                File[] vers = cacheRoot.listFiles(File::isDirectory);
                if (vers != null) for (File v : vers) {
                    new File(v, "discovery.cache").delete();
                    new File(v, "config_merged.cache").delete();
                }
            }
        } catch (IOException | RuntimeException e) { /* best effort: never block launch */ }
    }

    /**
     * The {@code DM_CHEATS} line, staging the enabled mods' {@code cheats/*.txt} into {@code <files>/mods_stage/<titleId>/cheats} (first enabled
     * mod wins a same-named file); null when no enabled mod ships any cheats, leaving the host's own default ({@code <DM_ROOT>/cheats}) in force.
     * The staging folder is small (plain text cheat files), so this runs synchronously on the launch path, same as the DLC-link setup beside it.
     */
    public static String cheatsEnv(Context c, File gameHome, String titleId) { return cheatsEnv(c, gameHome, titleId, null); }

    /** The enabled mods' cheats folders for a start of packDir, first mod first: what the launcher merges into upstream's cheat list when the game has one
     *  (dev.peanuts.app.ModCheats), in place of the staged folder below */
    public static List<File> cheatsDirs(File gameHome, String titleId, File packDir) { return ModStore.enabledCheatsDirs(forStart(gameHome, titleId, packDir)); }

    /** As above for a start of packDir: a code mod's cheats only with its build ({@link #forStart}) */
    public static String cheatsEnv(Context c, File gameHome, String titleId, File packDir) {
        List<File> dirs = ModStore.enabledCheatsDirs(forStart(gameHome, titleId, packDir));
        if (dirs.isEmpty()) return null;
        File stage = new File(new File(c.getFilesDir(), "mods_stage"), titleId.toUpperCase(java.util.Locale.ROOT) + "/cheats");
        try {
            ModImporter.deleteTree(stage);
            stage.mkdirs();
            for (File dir : dirs) {
                File[] files = dir.listFiles();
                if (files == null) continue;
                for (File f : files) {
                    if (!f.isFile()) continue;
                    File dst = new File(stage, f.getName());
                    if (dst.exists()) continue;   // the first (highest-priority) enabled mod's file for this name wins
                    Files.copy(f.toPath(), dst.toPath(), StandardCopyOption.COPY_ATTRIBUTES);
                }
            }
        } catch (IOException e) {
            return null;   // staging failed: play with the host's own default cheats folder rather than fail the launch over cosmetic cheats
        }
        return "DM_CHEATS=" + stage.getPath();
    }
}
