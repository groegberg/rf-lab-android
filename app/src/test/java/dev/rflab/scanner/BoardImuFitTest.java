package dev.rflab.scanner;

import static org.junit.Assert.*;

import java.util.ArrayList;
import java.util.List;
import org.apache.commons.math3.geometry.euclidean.threed.Rotation;
import org.apache.commons.math3.geometry.euclidean.threed.Vector3D;
import org.junit.Test;

public class BoardImuFitTest {
  private static final Rotation CAMERA_FROM_IMU =
      new Rotation(new Vector3D(1, -1, .1), 2.7, BoardImuFit.ACTIVE);
  private static final Vector3D LEVER = new Vector3D(.025, -.04, .01);
  private static final double OFFSET = .012;

  private static double wave(double t, double f) {
    double u = Math.max(0, t - 2.0);
    return (1 - Math.exp(-u * u)) * Math.sin(f * u);
  }

  private static Rotation camera(double t) {
    return new Rotation(Vector3D.PLUS_K, .35 * wave(t, 2.4), BoardImuFit.ACTIVE)
        .applyTo(new Rotation(Vector3D.PLUS_J, .28 * wave(t, 3.2), BoardImuFit.ACTIVE))
        .applyTo(new Rotation(Vector3D.PLUS_I, .31 * wave(t, 3.8), BoardImuFit.ACTIVE));
  }

  private static Vector3D center(double t) {
    return new Vector3D(.19 * wave(t, 2.8), .13 * wave(t, 1.9), .17 * wave(t, 2.25));
  }

  private static Vector3D imuPos(double t) {
    return center(t).add(camera(t).applyTo(LEVER));
  }

  private static List<BoardImuFit.Imu> imu() {
    List<BoardImuFit.Imu> data = new ArrayList<>();
    final double dt = .00025;
    Vector3D gravity = new Vector3D(0, 0, -9.81), bias = new Vector3D(.003, -.002, .001);
    for (int k = 0; k < 7900; k++) {
      double s = k / 200.0, t = s - OFFSET;
      Rotation w = camera(t).applyTo(CAMERA_FROM_IMU);
      Rotation left = camera(t - dt).applyTo(CAMERA_FROM_IMU),
          right = camera(t + dt).applyTo(CAMERA_FROM_IMU);
      Vector3D omega = BoardImuFit.log(left.applyInverseTo(right)).scalarMultiply(1 / (2 * dt));
      Vector3D acc =
          imuPos(t + dt)
              .add(imuPos(t - dt))
              .subtract(imuPos(t).scalarMultiply(2))
              .scalarMultiply(1 / (dt * dt));
      data.add(new BoardImuFit.Imu(s, omega.add(bias), w.applyInverseTo(acc.subtract(gravity))));
    }
    return data;
  }

  @Test
  public void recoversMetricLeverAndClockWithIndependentMotion() {
    List<BoardImuFit.Pose> poses = new ArrayList<>();
    for (int k = 16; k < 305; k++) {
      double t = k / 8.;
      poses.add(new BoardImuFit.Pose(t, camera(t), center(t)));
    }
    BoardImuFit.Result fit = new BoardImuFit(imu()).solve(poses);
    assertEquals(OFFSET, fit.shift, .003);
    assertTrue(Rotation.distance(CAMERA_FROM_IMU, fit.camFromImu) < Math.toRadians(1));
    assertTrue(LEVER.distance(fit.imuInCam) < .012);
  }

  @Test
  public void stationaryBoardCannotProduceCalibration() {
    List<BoardImuFit.Pose> poses = new ArrayList<>();
    for (int k = 16; k < 210; k++)
      poses.add(new BoardImuFit.Pose(k / 8., Rotation.IDENTITY, Vector3D.ZERO));
    assertThrows(IllegalArgumentException.class, () -> new BoardImuFit(imu()).solve(poses));
  }
}
