package com.openvins.android;

import android.content.Context;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;

public final class CalibrationRuntime {
  private static final ArrayDeque<long[]> timing = new ArrayDeque<>();

  private CalibrationRuntime() {}

  public static synchronized void capture(TotalCaptureResult r) {
    Long t = r.get(CaptureResult.SENSOR_TIMESTAMP),
        e = r.get(CaptureResult.SENSOR_EXPOSURE_TIME),
        s = r.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW);
    if (t == null) return;
    if (timing.size() >= 12000) timing.removeFirst();
    timing.addLast(new long[] {t, e == null ? -1 : e, s == null ? -1 : s});
  }

  public static File latest(Context c) {
    File[] dirs = new File(c.getExternalFilesDir(null), "sessions").listFiles();
    File last = null;
    if (dirs != null)
      for (File f : dirs)
        if (new File(f, "imu0.csv").isFile()
            && (last == null || f.getName().compareTo(last.getName()) > 0)) last = f;
    return last;
  }

  public static synchronized void finish(Context c) {
    File dir = latest(c);
    if (dir == null) return;
    File[] imgs = new File(dir, "cam0").listFiles((d, n) -> n.matches("[0-9]+\\.png"));
    if (imgs == null || imgs.length == 0) return;
    Arrays.sort(imgs);
    long lo = Long.parseLong(imgs[0].getName().split("\\.")[0]),
        hi = Long.parseLong(imgs[imgs.length - 1].getName().split("\\.")[0]);
    try (BufferedWriter w =
        Files.newBufferedWriter(new File(dir, "config/camera_timing.csv").toPath())) {
      w.write("timestamp_ns,exposure_ns,rolling_shutter_skew_ns\n");
      for (long[] r : timing)
        if (r[0] >= lo - 2 && r[0] <= hi + 2) w.write(r[0] + "," + r[1] + "," + r[2] + "\n");
    } catch (IOException e) {
      android.util.Log.w("RFCalibration", "Frame timing export", e);
    }
  }

  public static String read(File f) throws IOException {
    return new String(Files.readAllBytes(f.toPath()), java.nio.charset.StandardCharsets.UTF_8);
  }

  public static File profile(Context c) {
    return new File(c.getFilesDir(), "vio_board_profile.properties");
  }

  public static String signature(File dir) throws IOException {
    Properties cam = new Properties();
    try (Reader r =
        Files.newBufferedReader(new File(dir, "PIXEL_CAMERA_CAPTURE_EVIDENCE.txt").toPath())) {
      cam.load(r);
    }
    StringBuilder id = new StringBuilder(android.os.Build.MODEL);
    for (String key :
        new String[] {
          "camera_id",
          "active_physical_id",
          "image_width",
          "image_height",
          "zoom_ratio",
          "af_mode",
          "ois_mode",
          "eis_mode",
          "distortion_correction_mode",
          "timestamp_source"
        }) {
      String v = cam.getProperty(key, "UNKNOWN");
      if (key.equals("active_physical_id")
          && "false".equals(cam.getProperty("logical_multi_camera")))
        v = cam.getProperty("camera_id", "UNKNOWN");
      if (v.equals("UNKNOWN") || v.isEmpty())
        throw new IOException("Kameramodus unvollständig: " + key);
      id.append('|').append(v);
    }
    if (!"OFF".equals(cam.getProperty("eis_mode"))
        || !"OFF".equals(cam.getProperty("ois_mode"))
        || !"OFF".equals(cam.getProperty("af_mode")))
      throw new IOException("Optik für Kalibrierung auf festen Modus stellen");
    if (!"false".equals(cam.getProperty("physical_camera_changed"))
        || !"REALTIME".equals(cam.getProperty("timestamp_source")))
      throw new IOException("Wechselnde Kamera oder unbekannte Zeitbasis");
    return id.toString();
  }

  public static String root(Context c) throws IOException {
    File base = c.getExternalFilesDir(null);
    if (base == null) throw new IOException("App-Speicher fehlt");
    if (!profile(c).isFile()) return base.toString();
    Properties profile = new Properties();
    try (Reader r = Files.newBufferedReader(profile(c).toPath())) {
      profile.load(r);
    }
    File src = new File(base, "config");
    if (!signature(src).equals(profile.getProperty("camera")))
      throw new IOException("Profil passt nicht zur aktiven Kamera");
    File dest = new File(base, "board_profile/config");
    Files.createDirectories(dest.toPath());
    for (String name :
        new String[] {
          "estimator_config.yaml",
          "kalibr_imu_chain.yaml",
          "kalibr_imucam_chain.yaml",
          "PIXEL_CAMERA_CAPTURE_EVIDENCE.txt",
          "PIXEL_CALIBRATION_WARNING.txt"
        }) {
      String s = read(new File(src, name));
      if (name.equals("kalibr_imucam_chain.yaml")) {
        s =
            replace(
                s,
                "(?m)^  T_cam_imu:[^\\n]*\\n(?:[ \\t]+-.*(?:\\n|$)){4}",
                profile.getProperty("matrix") + "\n");
        s =
            replace(
                s,
                "(?m)^  timeshift_cam_imu:.*$",
                "  timeshift_cam_imu: " + profile.getProperty("offset"));
      }
      if (name.equals("estimator_config.yaml"))
        for (String key :
            new String[] {"calib_cam_extrinsics", "calib_cam_timeoffset", "calib_cam_intrinsics"})
          s = replace(s, "(?m)^" + key + ":.*$", key + ": false");
      if (name.equals("PIXEL_CALIBRATION_WARNING.txt"))
        s += "\nprofile=RF Lab dynamic board\n" + profile.getProperty("summary") + "\n";
      Files.write(
          new File(dest, name).toPath(), s.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }
    return dest.getParent();
  }

  private static String replace(String s, String regex, String value) throws IOException {
    Matcher m = Pattern.compile(regex).matcher(s);
    if (!m.find()) throw new IOException("Kalibrierdatei unvollständig");
    return m.replaceFirst(Matcher.quoteReplacement(value));
  }
}
