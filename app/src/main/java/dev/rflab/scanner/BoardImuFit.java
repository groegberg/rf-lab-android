package dev.rflab.scanner;

import java.util.*;
import org.apache.commons.math3.geometry.euclidean.threed.*;
import org.apache.commons.math3.linear.*;

/** Fit t_imu=t_image+offset and IMU -> camera using metric board poses. */
final class BoardImuFit {
  static final RotationConvention ACTIVE = RotationConvention.VECTOR_OPERATOR;

  static class Pose {
    final double t;
    final Rotation worldFromCamera;
    final Vector3D center;

    Pose(double t, Rotation r, Vector3D p) {
      this.t = t;
      worldFromCamera = r;
      center = p;
    }
  }

  static class Imu {
    final double t;
    final Vector3D omega, acc;

    Imu(double t, Vector3D w, Vector3D a) {
      this.t = t;
      omega = w;
      acc = a;
    }
  }

  static class Result {
    Rotation camFromImu;
    double shift, angularError, accelError;
    Vector3D imuInCam;
  }

  static void need(boolean ok, String text) {
    if (!ok) throw new IllegalArgumentException(text);
  }

  static Rotation exp(Vector3D v) {
    double n = v.getNorm();
    return n < 1e-12 ? Rotation.IDENTITY : new Rotation(v, n, ACTIVE);
  }

  static Vector3D log(Rotation r) {
    return r.getAxis(ACTIVE).scalarMultiply(r.getAngle());
  }

  static Rotation interp(Rotation a, Rotation b, double u) {
    return a.applyTo(exp(log(a.applyInverseTo(b)).scalarMultiply(u)));
  }

  private final List<Imu> imu;
  private final Rotation[] integrated;

  BoardImuFit(List<Imu> data) {
    imu = data;
    need(data.size() > 100, "IMU-Daten fehlen");
    Vector3D bias = Vector3D.ZERO;
    int n = 0;
    double sq = 0;
    for (Imu i : data) {
      if (i.t - data.get(0).t > 1.5) break;
      bias = bias.add(i.omega);
      sq += i.omega.getNormSq();
      n++;
    }
    need(
        n > 50 && Math.sqrt(sq / n) < .045,
        "Für den Start das Handy zwei Sekunden ruhig abstützen.");
    bias = bias.scalarMultiply(1.0 / n);
    integrated = new Rotation[data.size()];
    integrated[0] = Rotation.IDENTITY;
    for (int k = 1; k < data.size(); k++) {
      Imu a = data.get(k - 1), b = data.get(k);
      double dt = b.t - a.t;
      need(dt > 0 && dt < .04, "Unterbrechung im IMU-Datenstrom");
      Vector3D mean = new Vector3D(.5, a.omega, .5, b.omega).subtract(bias);
      integrated[k] = integrated[k - 1].applyTo(exp(mean.scalarMultiply(dt)));
    }
  }

  int index(double t) {
    int a = 0, b = imu.size() - 1;
    while (b - a > 1) {
      int m = (a + b) / 2;
      if (imu.get(m).t <= t) a = m;
      else b = m;
    }
    return a;
  }

  Rotation gyro(double t) {
    int j = index(t);
    return interp(
        integrated[j], integrated[j + 1], (t - imu.get(j).t) / (imu.get(j + 1).t - imu.get(j).t));
  }

  static double rms(double sum, int n) {
    return Math.sqrt(sum / n);
  }

  private Result fitRotation(List<Pose> poses, int split, boolean train, double offset) {
    return fitRotation(poses, split, train, offset, null);
  }

  private Result fitRotation(
      List<Pose> poses, int split, boolean train, double offset, Rotation fixed) {
    List<Vector3D> camera = new ArrayList<>(), body = new ArrayList<>();
    RealMatrix h = new Array2DRowRealMatrix(3, 3);
    for (int k = train ? 1 : split + 1; k < (train ? split : poses.size()); k++) {
      Pose a = poses.get(k - 1), b = poses.get(k);
      double dt = b.t - a.t;
      if (dt < .06
          || dt > .35
          || a.t + offset <= imu.get(0).t
          || b.t + offset >= imu.get(imu.size() - 1).t) continue;
      Vector3D v = log(a.worldFromCamera.applyInverseTo(b.worldFromCamera));
      if (v.getNorm() < .012 || v.getNorm() > .48) continue;
      Vector3D u = log(gyro(a.t + offset).applyInverseTo(gyro(b.t + offset)));
      body.add(u);
      camera.add(v);
      for (int i = 0; i < 3; i++)
        for (int j = 0; j < 3; j++) h.addToEntry(i, j, v.toArray()[i] * u.toArray()[j]);
    }
    need(body.size() >= (train ? 28 : 12), "Zu wenige Drehbewegungen mit sichtbarem Muster");
    SingularValueDecomposition svd = new SingularValueDecomposition(h);
    double[] sv = svd.getSingularValues();
    need(
        sv[2] > .025 * sv[0], "Nicken, Schwenken und Rollen in beiden Aufnahmehälften wiederholen");
    RealMatrix u = svd.getU(), vt = svd.getVT(), sign = MatrixUtils.createRealIdentityMatrix(3);
    sign.setEntry(2, 2, Math.signum(new LUDecomposition(u.multiply(vt)).getDeterminant()));
    Result r = new Result();
    r.camFromImu =
        fixed == null ? new Rotation(u.multiply(sign).multiply(vt).getData(), 1e-8) : fixed;
    double sum = 0;
    for (int k = 0; k < body.size(); k++)
      sum += r.camFromImu.applyTo(body.get(k)).distanceSq(camera.get(k));
    r.angularError = rms(sum, body.size());
    r.shift = offset;
    return r;
  }

  private Result search(List<Pose> poses, int split, boolean train) {
    Result best = null;
    for (int ms = -80; ms <= 80; ms += 2) {
      Result r = fitRotation(poses, split, train, .001 * ms);
      if (best == null || r.angularError < best.angularError) best = r;
    }
    need(Math.abs(best.shift) < .079, "Zeitversatz am Rand des Suchbereichs");
    return best;
  }

  Result solve(List<Pose> poses) {
    need(poses.size() >= 70, "Zu wenige erkannte Muster. Die gesamte Tafel im Bild halten.");
    int split = poses.size() * 2 / 3;
    Result fit = search(poses, split, true), validation = search(poses, split, false);
    need(
        Math.abs(fit.shift - validation.shift) <= .014
            && Rotation.distance(fit.camFromImu, validation.camFromImu) < .075,
        "Zeitversatz oder Ausrichtung zwischen Aufnahmeabschnitten widersprüchlich");
    Result heldOut = fitRotation(poses, split, false, fit.shift, fit.camFromImu);
    need(
        Math.max(fit.angularError, heldOut.angularError) < .022,
        "Bild- und Gyrodrehung stimmen zu wenig überein");
    Result longer = fitRotation(poses, split, true, fit.shift + .025),
        shorter = fitRotation(poses, split, true, fit.shift - .025);
    need(
        Math.min(longer.angularError, shorter.angularError) > fit.angularError + .00045,
        "Drehgeschwindigkeit öfter ändern, damit der Zeitversatz messbar wird");
    double[] train = translation(poses.subList(0, split), fit, null),
        test = translation(poses.subList(split, poses.size()), fit, train);
    fit.imuInCam = new Vector3D(Arrays.copyOf(train, 3));
    Vector3D other = new Vector3D(Arrays.copyOf(test, 3));
    need(
        fit.imuInCam.getNorm() < .20 && other.getNorm() < .20 && fit.imuInCam.distance(other) < .04,
        "Kamera-IMU-Abstand nicht wiederholbar. Mehr seitliche und vorwärts/rückwärts gerichtete"
            + " Bewegung.");
    fit.angularError = heldOut.angularError;
    fit.accelError = test[6];
    return fit;
  }

  // Difference of consecutive mean velocities. The integral of acceleration
  // has triangular weights; constant gravity is a nuisance parameter.
  private double[] translation(List<Pose> poses, Result r, double[] fit) {
    List<double[]> rows = new ArrayList<>();
    List<Double> rhs = new ArrayList<>();
    double span = 0;
    for (int j = 0; j + 6 < poses.size(); j += 2) {
      Pose a = poses.get(j), b = poses.get(j + 3), c = poses.get(j + 6);
      double l = b.t - a.t, h = c.t - b.t;
      if (l < .23
          || h < .23
          || l > .8
          || h > .8
          || a.t + r.shift < imu.get(0).t
          || c.t + r.shift > imu.get(imu.size() - 1).t) continue;
      boolean continuous = true;
      for (int k = j + 1; k <= j + 6; k++)
        if (poses.get(k).t - poses.get(k - 1).t > .32
            || Rotation.distance(poses.get(k).worldFromCamera, poses.get(k - 1).worldFromCamera)
                > .5) continuous = false;
      if (!continuous) continue;
      span = Math.max(span, c.center.distance(a.center));
      RealMatrix m =
          MatrixUtils.createRealMatrix(c.worldFromCamera.getMatrix())
              .scalarMultiply(1 / h)
              .add(
                  MatrixUtils.createRealMatrix(a.worldFromCamera.getMatrix()).scalarMultiply(1 / l))
              .subtract(
                  MatrixUtils.createRealMatrix(b.worldFromCamera.getMatrix())
                      .scalarMultiply(1 / l + 1 / h));
      Vector3D dv =
          c.center
              .subtract(b.center)
              .scalarMultiply(1 / h)
              .subtract(b.center.subtract(a.center).scalarMultiply(1 / l));
      Vector3D measured = Vector3D.ZERO;
      int n = j;
      for (int k = index(a.t + r.shift); k + 1 < imu.size(); k++) {
        Imu v = imu.get(k), w = imu.get(k + 1);
        double t0 = Math.max(a.t, v.t - r.shift), t1 = Math.min(c.t, w.t - r.shift);
        if (t0 >= c.t) break;
        if (t1 <= t0) continue;
        double tm = (t0 + t1) / 2;
        while (n < j + 5 && tm > poses.get(n + 1).t) n++;
        Pose p = poses.get(n), q = poses.get(n + 1);
        Rotation rw = interp(p.worldFromCamera, q.worldFromCamera, (tm - p.t) / (q.t - p.t));
        double weight = tm < b.t ? (tm - a.t) / l : (c.t - tm) / h;
        measured =
            measured.add(
                weight * (t1 - t0),
                rw.applyTo(r.camFromImu.applyTo(new Vector3D(.5, v.acc, .5, w.acc))));
      }
      double time = (l + h) / 2;
      for (int axis = 0; axis < 3; axis++) {
        double[] row = Arrays.copyOf(m.getRow(axis), 6);
        row[axis + 3] = -time;
        rows.add(row);
        rhs.add(measured.subtract(dv).toArray()[axis]);
      }
    }
    need(
        span > .10 && rows.size() >= 36,
        "Mehr Verschiebung mit vollständig sichtbarem Muster erforderlich");
    RealMatrix matrix = MatrixUtils.createRealMatrix(rows.toArray(new double[0][]));
    SingularValueDecomposition svd = new SingularValueDecomposition(matrix);
    need(svd.getConditionNumber() < 100, "Bewegung erlaubt keine stabile Abstandsbestimmung");
    double[] y = new double[rhs.size()];
    for (int i = 0; i < y.length; i++) y[i] = rhs.get(i);
    RealVector target = new ArrayRealVector(y), x = svd.getSolver().solve(target);
    RealVector prediction = fit == null ? x : new ArrayRealVector(Arrays.copyOf(fit, 6));
    double g = x.getSubVector(3, 3).getNorm(),
        err = matrix.operate(prediction).subtract(target).getNorm() / Math.sqrt(y.length);
    need(
        Math.abs(g - 9.81) < .65 && err < .18,
        "Beschleunigung und metrische Bildbewegung widersprechen sich");
    double[] out = Arrays.copyOf(x.toArray(), 7);
    out[6] = err;
    return out;
  }
}
