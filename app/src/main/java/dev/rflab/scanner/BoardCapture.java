package dev.rflab.scanner;

import com.openvins.android.CalibrationRuntime;
import java.io.*;
import java.util.*;
import java.util.regex.*;
import org.apache.commons.math3.geometry.euclidean.threed.*;
import org.opencv.calib3d.Calib3d;
import org.opencv.core.*;
import org.opencv.imgcodecs.Imgcodecs;
import org.opencv.imgproc.Imgproc;

final class BoardCapture {
  interface Progress {
    void show(int done, int total, int found);
  }

  static double[] vector(String yaml, String key, int count) {
    Matcher m = Pattern.compile("(?m)^  " + key + ": *\\[([^\\]]+)\\]").matcher(yaml);
    BoardImuFit.need(m.find(), "Kameraprofil fehlt: " + key);
    String[] fields = m.group(1).split(",");
    BoardImuFit.need(fields.length == count, "Kameraprofil ungültig");
    double[] values = new double[count];
    for (int k = 0; k < count; k++) values[k] = Double.parseDouble(fields[k].trim());
    return values;
  }

  static Properties estimate(File session, double pitch, Progress progress) throws IOException {
    File config = new File(session, "config");
    String id = CalibrationRuntime.signature(config);
    String yaml = CalibrationRuntime.read(new File(config, "kalibr_imucam_chain.yaml"));
    double[] intr = vector(yaml, "intrinsics", 4),
        dist = vector(yaml, "distortion_coeffs", 4),
        size = vector(yaml, "resolution", 2);
    List<BoardImuFit.Imu> imu = new ArrayList<>();
    try (BufferedReader br = new BufferedReader(new FileReader(new File(session, "imu0.csv")))) {
      br.readLine();
      String line;
      while ((line = br.readLine()) != null) {
        String[] f = line.split(",");
        if (f.length != 7) throw new IOException("IMU-Zeile unvollständig");
        double[] v = new double[7];
        for (int k = 0; k < 7; k++) {
          v[k] = Double.parseDouble(f[k]);
          BoardImuFit.need(Double.isFinite(v[k]), "IMU-Wert ungültig");
        }
        imu.add(
            new BoardImuFit.Imu(
                v[0] * 1e-9, new Vector3D(v[1], v[2], v[3]), new Vector3D(v[4], v[5], v[6])));
      }
    }
    BoardImuFit solver = new BoardImuFit(imu);
    File[] files = new File(session, "cam0").listFiles((f, n) -> n.matches("[0-9]+\\.png"));
    BoardImuFit.need(files != null && files.length >= 70, "Zu wenige Graubilder aufgenommen");
    Arrays.sort(files, Comparator.comparingLong(BoardCapture::timestamp));
    BoardImuFit.need(
        files.length <= 1100, "Bitte eine kürzere Kalibrieraufnahme verwenden (40–75 s).");
    Mat K = Mat.eye(3, 3, CvType.CV_64F);
    K.put(0, 0, intr[0], 0, intr[2], 0, intr[1], intr[3], 0, 0, 1);
    MatOfDouble D = new MatOfDouble(dist);
    MatOfPoint3f object = new MatOfPoint3f();
    Point3[] model = new Point3[54];
    for (int y = 0; y < 6; y++)
      for (int x = 0; x < 9; x++) model[9 * y + x] = new Point3(x * pitch, y * pitch, 0);
    object.fromArray(model);
    List<BoardImuFit.Pose> poses = new ArrayList<>();
    try {
      for (int j = 0; j < files.length; j++) {
        if (Thread.currentThread().isInterrupted()) throw new IOException("Auswertung beendet");
        Mat im = Imgcodecs.imread(files[j].toString(), Imgcodecs.IMREAD_GRAYSCALE);
        try {
          if (im.cols() == (int) size[0] && im.rows() == (int) size[1]) {
            BoardImuFit.Pose p = pose(im, K, D, object, timestamp(files[j]) * 1e-9);
            if (p != null) poses.add(p);
          }
        } finally {
          im.release();
        }
        if (j % 8 == 0) progress.show(j + 1, files.length, poses.size());
      }
    } finally {
      K.release();
      D.release();
      object.release();
    }
    BoardImuFit.Result fit = solver.solve(poses);
    double[][] rot = fit.camFromImu.getMatrix();
    double[] lever = fit.imuInCam.toArray();
    StringBuilder matrix = new StringBuilder("  T_cam_imu:\n");
    for (int j = 0; j < 3; j++)
      matrix.append(
          String.format(
              Locale.US,
              "    - [%.10f, %.10f, %.10f, %.10f]\n",
              rot[j][0],
              rot[j][1],
              rot[j][2],
              lever[j]));
    matrix.append("    - [0.0, 0.0, 0.0, 1.0]");
    Properties result = new Properties();
    result.setProperty("matrix", matrix.toString());
    result.setProperty("camera", id);
    result.setProperty("offset", Double.toString(fit.shift));
    result.setProperty(
        "summary",
        String.format(
            Locale.GERMANY,
            "%d Musterposen · Zeitversatz %.0f ms · Kamera–IMU-Abstand %.1f cm · Prüfbewegung %.2f°"
                + " RMS",
            poses.size(),
            fit.shift * 1000,
            fit.imuInCam.getNorm() * 100,
            Math.toDegrees(fit.angularError)));
    return result;
  }

  static long timestamp(File f) {
    return Long.parseLong(f.getName().split("\\.")[0]);
  }

  private static BoardImuFit.Pose pose(
      Mat im, Mat K, MatOfDouble D, MatOfPoint3f object, double t) {
    MatOfPoint2f corners = new MatOfPoint2f(), projected = new MatOfPoint2f();
    Mat rv = new Mat(), tv = new Mat(), rot = new Mat();
    try {
      if (!Calib3d.findChessboardCorners(
          im,
          new Size(9, 6),
          corners,
          Calib3d.CALIB_CB_ADAPTIVE_THRESH
              | Calib3d.CALIB_CB_NORMALIZE_IMAGE
              | Calib3d.CALIB_CB_FAST_CHECK)) return null;
      Imgproc.cornerSubPix(
          im, corners, new Size(4, 4), new Size(-1, -1), new TermCriteria(3, 20, .02));
      Point[] p = corners.toArray();
      Point o = p[0], u = p[1], v = p[9];
      double black = sample(im, o, u, v, -.5, -.5), white = sample(im, o, u, v, .5, -.5);
      if (!Double.isFinite(black + white) || Math.abs(black - white) < 30) return null;
      if (black > white) {
        Collections.reverse(Arrays.asList(p));
        corners.fromArray(p);
      }
      if (!Calib3d.solvePnP(object, corners, K, D, rv, tv)) return null;
      Calib3d.projectPoints(object, rv, tv, K, D, projected);
      if (Core.norm(corners, projected, Core.NORM_L2) / Math.sqrt(p.length) > .85) return null;
      Calib3d.Rodrigues(rv, rot);
      double[] a = new double[9], b = new double[3];
      rot.get(0, 0, a);
      tv.get(0, 0, b);
      if (b[2] <= 0) return null;
      Rotation world =
          new Rotation(
              new double[][] {{a[0], a[3], a[6]}, {a[1], a[4], a[7]}, {a[2], a[5], a[8]}}, 1e-8);
      return new BoardImuFit.Pose(t, world, world.applyTo(new Vector3D(b)).negate());
    } finally {
      corners.release();
      projected.release();
      rv.release();
      tv.release();
      rot.release();
    }
  }

  private static double sample(Mat im, Point o, Point u, Point v, double x, double y) {
    int col = (int) Math.round(o.x + x * (u.x - o.x) + y * (v.x - o.x)),
        row = (int) Math.round(o.y + x * (u.y - o.y) + y * (v.y - o.y));
    return row >= 0 && row < im.rows() && col >= 0 && col < im.cols()
        ? im.get(row, col)[0]
        : Double.NaN;
  }
}
