package dev.rflab.scanner;

import android.app.*;
import android.content.Context;
import android.util.AtomicFile;
import android.widget.*;
import com.openvins.android.CalibrationRuntime;
import java.io.*;
import java.util.Properties;

public final class BoardCalibrationMenu {
  private BoardCalibrationMenu() {}

  public static void attach(Activity a, LinearLayout row, Button start) {
    Button button = new Button(a);
    button.setText("Kalibrieren");
    button.setAllCaps(false);
    button.setTextSize(12);
    row.addView(button, new LinearLayout.LayoutParams(0, -1, 1));
    button.setOnClickListener(v -> open(a, start));
  }

  private static void open(Activity a, Button start) {
    if (start.getText().toString().contains("stoppen")) {
      Toast.makeText(a, "Scan zuerst stoppen.", Toast.LENGTH_LONG).show();
      return;
    }
    File last = CalibrationRuntime.latest(a);
    AlertDialog.Builder b =
        new AlertDialog.Builder(a)
            .setTitle("Kamera und IMU kalibrieren")
            .setMessage(
                "Tafel mit 10 × 7 Feldern flach befestigen. Aufnahme starten und das Pixel zuerst 2"
                    + " Sekunden abstützen. Dann 40–75 Sekunden nicken, schwenken, rollen und in"
                    + " alle drei Richtungen verschieben. Geschwindigkeit variieren und die"
                    + " Bewegungen in der zweiten Hälfte wiederholen. Alle Felder im Bild halten."
                    + " Anschließend Scan stoppen und hier auswerten.\n\n"
                    + "Profil: "
                    + (CalibrationRuntime.profile(a).isFile() ? "aktiv" : "Camera2-Startwerte"))
            .setPositiveButton("Aufnahme starten", (d, w) -> start.performClick())
            .setNegativeButton("Schließen", null);
    b.setNeutralButton(
        "Profil / Auswertung",
        (d, w) -> {
          String[] items = {
            "Aufnahme auswerten" + (last == null ? "" : " · " + last.getName()),
            "Profil deaktivieren"
          };
          new AlertDialog.Builder(a)
              .setTitle("Kalibrierprofil")
              .setItems(
                  items,
                  (dlg, i) -> {
                    if (i == 1) {
                      new AtomicFile(CalibrationRuntime.profile(a)).delete();
                      Toast.makeText(a, "Camera2-Startwerte ab nächstem Scan", Toast.LENGTH_LONG)
                          .show();
                      return;
                    }
                    if (last == null) {
                      Toast.makeText(a, "Zuerst die Tafel aufnehmen.", Toast.LENGTH_LONG).show();
                      return;
                    }
                    EditText field = new EditText(a);
                    field.setSingleLine(true);
                    field.setInputType(8194);
                    field.setText("25");
                    new AlertDialog.Builder(a)
                        .setTitle("Gemessene Feldbreite in mm")
                        .setView(field)
                        .setPositiveButton(
                            "Auswerten",
                            (di, k) -> {
                              try {
                                double mm =
                                    Double.parseDouble(
                                        field.getText().toString().trim().replace(',', '.'));
                                if (!(mm >= 5 && mm <= 100)) throw new NumberFormatException();
                                run(a, last, mm / 1000);
                              } catch (NumberFormatException e) {
                                Toast.makeText(
                                        a,
                                        "Feldbreite zwischen 5 und 100 mm eingeben.",
                                        Toast.LENGTH_LONG)
                                    .show();
                              }
                            })
                        .setNegativeButton("Zurück", null)
                        .show();
                  })
              .show();
        });
    b.show();
  }

  private static void run(Activity a, File source, double pitch) {
    ProgressDialog progress = new ProgressDialog(a);
    progress.setMessage("Muster wird gesucht …");
    progress.setCancelable(true);
    progress.show();
    Thread worker =
        new Thread(
            () -> {
              try {
                Properties fit =
                    BoardCapture.estimate(
                        source,
                        pitch,
                        (i, n, k) ->
                            a.runOnUiThread(
                                () -> {
                                  if (!a.isDestroyed() && progress.isShowing())
                                    progress.setMessage(
                                        "Bild " + i + " / " + n + " · " + k + " Musterposen");
                                }));
                a.runOnUiThread(
                    () -> {
                      if (!a.isDestroyed() && !a.isFinishing() && progress.isShowing()) {
                        progress.dismiss();
                        new AlertDialog.Builder(a)
                            .setTitle("Kalibrierung geprüft")
                            .setMessage(
                                fit.getProperty("summary") + "\nFür den nächsten Scan verwenden?")
                            .setPositiveButton("Übernehmen", (d, w) -> save(a, fit))
                            .setNegativeButton("Verwerfen", null)
                            .show();
                      }
                    });
              } catch (Exception e) {
                a.runOnUiThread(
                    () -> {
                      if (!a.isDestroyed() && !a.isFinishing() && progress.isShowing()) {
                        progress.dismiss();
                        new AlertDialog.Builder(a)
                            .setTitle("Kalibrierung nicht übernommen")
                            .setMessage(e.getMessage())
                            .setPositiveButton("OK", null)
                            .show();
                      }
                    });
              }
            },
            "RF-board-fit");
    progress.setOnCancelListener(d -> worker.interrupt());
    worker.start();
  }

  private static void save(Context a, Properties fit) {
    AtomicFile f = new AtomicFile(CalibrationRuntime.profile(a));
    FileOutputStream out = null;
    try {
      out = f.startWrite();
      fit.store(out, "RF Lab dynamic calibration");
      f.finishWrite(out);
      Toast.makeText(a, "Profil für den nächsten Scan gespeichert", Toast.LENGTH_LONG).show();
    } catch (IOException e) {
      if (out != null) f.failWrite(out);
      Toast.makeText(a, "Speichern fehlgeschlagen", Toast.LENGTH_LONG).show();
    }
  }
}
