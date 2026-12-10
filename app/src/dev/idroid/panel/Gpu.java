// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.util.Log;
import android.view.Display;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Hardware rendering (gpu/README.md): the GPU's host, a process of this app beside iOS's.
 * The package carries it as three native libraries, the one place an app may execute a
 * file from: libgpuhost.so (gpu-host), libreims_vgpu.so (the library it holds the device
 * of) and libreims_vgpu_compile.so (the library's shader compile helper). iOS's side, the
 * Metal bundle, is among the package's assets and goes into the root at every boot, so
 * the two ends are always of one build.
 */
final class Gpu {
    private static final String TAG = "iDroid";
    /** The host's socket, in the abstract namespace: this app's processes alone may connect. */
    private static final String SOCKET = "@dev.idroid.panel.gpu";
    private static final String BUNDLE = "assets/gpu/reims-graphics.bundle/";
    /** The GPU's host, as the package carries it. */
    static final String HOST = "libgpuhost.so";
    static final String[] PROGRAMS = {HOST, "libreims_vgpu_compile.so", "libidroidrelay.so"};

    private Gpu() { }

    /**
     * Mesa's Turnip and what loads it (scripts/build-gpu.sh driver; gpu/README.md), where the
     * package carries them: the driver the host takes, through libidroid_vulkan.so and
     * libadrenotools (gpu-host --driver), where the device's own is below metal2vulkan's floor,
     * as Qualcomm's for the Adreno 740 is (no shaderInt64).
     */
    static final String TURNIP = "libvulkan_freedreno.so";
    private static final String SHIM = "libidroid_vulkan.so";
    /** Beside the root: the driver the last host that took a device had, "turnip" or "system". */
    private static final String DRIVER = "gpu-driver";

    /**
     * Starts the host and returns ikernel's options for a boot that draws with it; none
     * where there is no host to start (a package built without it, a file `no-gpu` beside
     * the root, a GPU the library does not take): iOS then draws on the CPU. The driver the
     * last boot's host had is tried first, then the other, where the package carries Turnip.
     */
    static List<String> start(Context c, File home) {
        String libs = c.getApplicationInfo().nativeLibraryDir;
        File host = new File(libs, HOST);
        if (!host.exists() || new File(home, "no-gpu").exists()) return Collections.emptyList();
        File dir = new File(home, "gpu"), log = new File(home, "gpu-host.log");
        new File(dir, "tmp").mkdirs();
        try {
            installBundle(c, new File(home, "root/System/Library/Extensions/reims-graphics.bundle"));
            log.delete();
            for (boolean turnip : drivers(c, home)) {
                // The frames go to this app's window through the relay the package carries for a
                // host of another user (the development boot's): for this one it only connects.
                // For debugging, a file gpu-host.args beside the root, one argument a line: the
                // host's options in place of -v (--trace: a line for each command buffer), after
                // the driver's, so that they can change them.
                List<String> cmd = new ArrayList<>();
                cmd.add(host.getPath());
                cmd.addAll(driver(c, turnip));
                List<String> flags = Kernel.lines(new File(home, "gpu-host.args"));
                if (flags.isEmpty()) cmd.add("-v"); else cmd.addAll(flags);
                Collections.addAll(cmd, "--display", libs + "/libidroidrelay.so", SOCKET);
                Process p = launch(cmd, dir, log);
                // It listens once it has its device: a moment where there is one.
                if (listens(p, log)) {
                    Log.i(TAG, "the GPU's host is up (" + (turnip ? "Turnip" : "the device's driver") + ")");
                    remember(home, turnip);
                    return options(c);
                }
                p.destroy();
                Log.w(TAG, "the GPU's host did not start with " + (turnip ? "Turnip" : "the device's driver"));
            }
            Log.w(TAG, "no GPU's host (files/gpu-host.log): drawing on the CPU");
        } catch (IOException | InterruptedException e) {
            Log.w(TAG, "no GPU's host: drawing on the CPU", e);
        }
        return Collections.emptyList();
    }

    enum Probe { YES, NO_HOST, REFUSED }

    /**
     * Can this device's GPU draw for iOS? The host is started as a boot starts it (without
     * the display, on a socket of its own) and asked nothing: it listens once the library
     * has taken the device. With the device's driver, then with Turnip where the package
     * carries it. A few seconds; not on the main thread.
     */
    static Probe probe(Context c) {
        File host = new File(c.getApplicationInfo().nativeLibraryDir, HOST);
        if (!host.exists()) return Probe.NO_HOST;
        File home = Kernel.home(c);
        File dir = new File(home, "gpu"), log = new File(home, "gpu-probe.log");
        new File(dir, "tmp").mkdirs();
        log.delete();
        try {
            for (boolean turnip : drivers(c, null)) {
                List<String> cmd = new ArrayList<>();
                cmd.add(host.getPath());
                cmd.addAll(driver(c, turnip));
                Collections.addAll(cmd, "-v", SOCKET + "-probe");
                Process p = launch(cmd, dir, log);
                boolean up = listens(p, log);
                p.destroy();
                if (up) {
                    remember(home, turnip);
                    return Probe.YES;
                }
            }
            Log.w(TAG, "the GPU's host did not start (files/gpu-probe.log)");
        } catch (IOException | InterruptedException e) {
            Log.w(TAG, "the GPU's host did not start", e);
        }
        return Probe.REFUSED;
    }

    /**
     * The drivers to try, in order: false for the device's own, true for Turnip. Turnip only
     * where the package carries it; first where the last host that took a device had it
     * (`home`'s record; none given: the device's own first).
     */
    private static List<Boolean> drivers(Context c, File home) {
        File libs = new File(c.getApplicationInfo().nativeLibraryDir);
        boolean carried = new File(libs, TURNIP).exists() && new File(libs, SHIM).exists();
        boolean last = carried && home != null && "turnip".equals(String.join("", Kernel.lines(new File(home, DRIVER))));
        List<Boolean> order = new ArrayList<>();
        order.add(last);
        if (carried) order.add(!last);
        return order;
    }

    /**
     * The host's options for a driver: none for the device's own; for Turnip, --driver, and on
     * the Adreno 740 (Snapdragon 8 Gen 2) Turnip's TP_UBWC_FLAG_HINT on. Every driver on the
     * device must set that hint alike, or what one writes compressed (UBWC) the other reads as
     * diamond-shaped black dots, worst while SurfaceFlinger composites another app's window over
     * this one on the GPU; Mesa leaves it off for the A740, the system drivers of recent firmware
     * set it (Xiaomi 13 Ultra on HyperOS, Android 16: V@0676). gpu-host.args, after these, can
     * turn it off again (--env FD_DEV_FEATURES=enable_tp_ubwc_flag_hint=0).
     */
    private static List<String> driver(Context c, boolean turnip) {
        List<String> o = new ArrayList<>();
        if (!turnip) return o;
        if (adreno740()) Collections.addAll(o, "--env", "FD_DEV_FEATURES=enable_tp_ubwc_flag_hint=1");
        Collections.addAll(o, "--driver", c.getApplicationInfo().nativeLibraryDir);
        return o;
    }

    /** Snapdragon 8 Gen 2, whose GPU is the Adreno 740 (Build.SOC_MODEL, Android 12 on). */
    private static boolean adreno740() {
        if (android.os.Build.VERSION.SDK_INT < 31) return false;
        String soc = android.os.Build.SOC_MODEL;
        return soc != null && (soc.startsWith("SM8550") || soc.startsWith("QCS8550"));
    }

    private static void remember(File home, boolean turnip) {
        if (home == null) return;
        try (OutputStream out = new FileOutputStream(new File(home, DRIVER))) {
            out.write((turnip ? "turnip\n" : "system\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (IOException e) {
            Log.w(TAG, "cannot record the GPU's driver", e);
        }
    }

    /** The host started in `dir`, its output added to `log`, its caches (compiled pipelines) under HOME. */
    private static Process launch(List<String> cmd, File dir, File log) throws IOException {
        ProcessBuilder b = new ProcessBuilder(cmd)
                .directory(dir)
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.appendTo(log));
        b.environment().put("HOME", dir.getPath());
        b.environment().put("TMPDIR", new File(dir, "tmp").getPath());
        return b.start();
    }

    /**
     * Whether the host listens within 15 s: once it has its device. A host that ends, or a
     * driver the library refuses (which it says, and then ends), is no.
     */
    private static boolean listens(Process p, File log) throws InterruptedException {
        long start = log.length();
        for (int i = 0; i < 150 && p.isAlive(); i++) {
            if (says(log, start, "listening on")) return true;
            Thread.sleep(100);
        }
        return says(log, start, "listening on");
    }

    /** What scripts/boot-gpu.sh gives ikernel, and why, is said there. */
    private static List<String> options(Context c) {
        List<String> o = new ArrayList<>();
        Collections.addAll(o, "--gpu", SOCKET, "--gpu-not", "cameracaptured",
                "--guest-env", "CA_DISABLE_PRECOMPILED_PIPELINES=1",
                "--guest-env", "CA_DISABLE_COMPRESSED_CG_IMAGES=1",
                "--guest-env", "RB_DISABLE_GPU=1",
                "--guest-env", "CA_DISABLE_COMPUTE_BLUR=1",
                "--guest-env", "CA_DISABLE_BACKDROP_COMPUTE=1");
        // iOS draws as often as this screen refreshes at its fastest.
        float fastest = 0;
        Display d = c.getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY);
        if (d != null) for (Display.Mode m : d.getSupportedModes()) fastest = Math.max(fastest, m.getRefreshRate());
        if (Math.round(fastest) > 60) Collections.addAll(o, "--refresh", String.valueOf(Math.round(fastest)));
        return o;
    }

    /** The bundle's files out of the package into `to`, where they differ. */
    private static void installBundle(Context c, File to) throws IOException {
        try (ZipFile apk = new ZipFile(c.getApplicationInfo().sourceDir)) {
            for (Enumeration<? extends ZipEntry> all = apk.entries(); all.hasMoreElements(); ) {
                ZipEntry e = all.nextElement();
                if (e.isDirectory() || !e.getName().startsWith(BUNDLE)) continue;
                File f = new File(to, e.getName().substring(BUNDLE.length()));
                if (!f.getCanonicalPath().startsWith(to.getCanonicalPath() + File.separator)) continue;
                f.getParentFile().mkdirs();
                try (InputStream in = apk.getInputStream(e)) {
                    byte[] bytes = readAll(in);
                    if (f.exists() && f.length() == bytes.length && java.util.Arrays.equals(bytes, readAll(f))) continue;
                    // A new file, not the old one written over: a process that has it mapped keeps its own.
                    File fresh = new File(f.getPath() + ".new");
                    try (OutputStream out = new FileOutputStream(fresh)) {
                        out.write(bytes);
                    }
                    if (!fresh.renameTo(f)) throw new IOException("cannot put " + f + " in place");
                }
            }
        }
    }

    private static byte[] readAll(InputStream in) throws IOException {
        java.io.ByteArrayOutputStream all = new java.io.ByteArrayOutputStream();
        byte[] buf = new byte[65536];
        for (int n; (n = in.read(buf)) > 0; ) all.write(buf, 0, n);
        return all.toByteArray();
    }

    private static byte[] readAll(File f) throws IOException {
        try (InputStream in = new java.io.FileInputStream(f)) {
            return readAll(in);
        }
    }

    /** Whether `log`, from byte `from` on (its first 64 KiB of that), says `what`. */
    private static boolean says(File log, long from, String what) {
        try (RandomAccessFile r = new RandomAccessFile(log, "r")) {
            r.seek(Math.min(from, r.length()));
            byte[] b = new byte[(int) Math.min(r.length() - r.getFilePointer(), 65536)];
            r.readFully(b);
            return new String(b, java.nio.charset.StandardCharsets.ISO_8859_1).contains(what);
        } catch (IOException e) {
            return false;
        }
    }
}
