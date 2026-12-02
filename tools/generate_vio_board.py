"""Generate the shared RF Lab camera and camera/IMU target, in physical units."""
import argparse

from reportlab.lib.pagesizes import A4, landscape
from reportlab.lib.units import mm
from reportlab.pdfgen import canvas


def make_board(filename):
    width, height = landscape(A4)
    cols, rows, pitch = 10, 7, 25 * mm
    left, top = (width - cols*pitch)/2, (height + rows*pitch)/2 + 2*mm
    page = canvas.Canvas(filename, pagesize=(width, height), invariant=1)
    page.setTitle("RF Lab - Kalibriertafel A4")
    page.setFillColorRGB(0, 0, 0)
    for row in range(rows):
        for col in range(cols):
            if (row + col) % 2 == 0:
                page.rect(left + col*pitch, top - (row+1)*pitch, pitch, pitch, stroke=0, fill=1)
    page.setFont("Helvetica", 9)
    page.drawCentredString(width/2, 8*mm,
        "RF Lab  |  10 x 7 Felder  |  25 mm je Feld  |  Druck bei 100 %  |  5 Felder = 125 mm")
    page.showPage()
    page.save()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("output")
    make_board(parser.parse_args().output)
