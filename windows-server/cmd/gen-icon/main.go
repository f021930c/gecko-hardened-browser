package main

import (
	"bytes"
	"encoding/binary"
	"flag"
	"image"
	"image/color"
	"image/png"
	"math"
	"os"
)

// Generates a crisp Gecko Browser shield icon as 1024x1024 PNG and 256x256 Windows ICO.
func renderIcon(size int) *image.NRGBA {
	img := image.NewNRGBA(image.Rect(0, 0, size, size))
	bg := color.NRGBA{0x0b, 0x10, 0x1b, 0xff}
	border := color.NRGBA{0x1e, 0x29, 0x3b, 0xff}
	emerald := color.NRGBA{0x10, 0xb9, 0x81, 0xff}
	emeraldLight := color.NRGBA{0x34, 0xd3, 0x99, 0xff}
	darkCheck := color.NRGBA{0x05, 0x2e, 0x16, 0xff}

	s := float64(size)
	rCorner := s * 0.22

	for y := 0; y < size; y++ {
		for x := 0; x < size; x++ {
			fx, fy := (float64(x)+0.5)/s, (float64(y)+0.5)/s

			// Rounded square mask
			dx := math.Max(math.Abs(float64(x)+0.5-s/2)-(s/2-rCorner), 0)
			dy := math.Max(math.Abs(float64(y)+0.5-s/2)-(s/2-rCorner), 0)
			dist := math.Hypot(dx, dy)
			if dist > rCorner {
				continue
			}
			c := bg
			if dist > rCorner-s*0.025 {
				c = border
			}

			// Shield silhouette centered at (0.5, 0.5)
			sx := math.Abs(fx - 0.5)
			inShield := false
			if fy >= 0.16 && fy <= 0.86 {
				var halfW float64
				if fy < 0.25 {
					// Top roof slope
					t := (fy - 0.16) / 0.09
					halfW = 0.04 + t*0.26
				} else if fy < 0.52 {
					halfW = 0.30
				} else {
					// Tapered shield bottom
					t := (fy - 0.52) / 0.34
					halfW = 0.30 * (1.0 - t*t)
				}
				if sx <= halfW {
					inShield = true
				}
			}
			if inShield {
				if fx < 0.5 {
					c = emerald
				} else {
					c = emeraldLight
				}
			}

			// Crisp checkmark inside shield: (0.37,0.50)->(0.47,0.60)->(0.65,0.40)
			d1 := distSeg(fx, fy, 0.37, 0.50, 0.47, 0.60)
			d2 := distSeg(fx, fy, 0.47, 0.60, 0.65, 0.40)
			if math.Min(d1, d2) <= 0.042 {
				c = darkCheck
			}
			img.SetNRGBA(x, y, c)
		}
	}
	return img
}

func distSeg(px, py, x1, y1, x2, y2 float64) float64 {
	dx, dy := x2-x1, y2-y1
	l2 := dx*dx + dy*dy
	if l2 == 0 {
		return math.Hypot(px-x1, py-y1)
	}
	t := math.Max(0, math.Min(1, ((px-x1)*dx+(py-y1)*dy)/l2))
	return math.Hypot(px-(x1+t*dx), py-(y1+t*dy))
}

func main() {
	pngOut := flag.String("png", "", "Output 1024x1024 PNG path")
	icoOut := flag.String("ico", "", "Output 256x256 ICO path")
	flag.Parse()

	if *pngOut != "" {
		f, err := os.Create(*pngOut)
		if err != nil {
			panic(err)
		}
		if err := png.Encode(f, renderIcon(1024)); err != nil {
			panic(err)
		}
		_ = f.Close()
	}

	if *icoOut != "" {
		var pngBuf bytes.Buffer
		if err := png.Encode(&pngBuf, renderIcon(256)); err != nil {
			panic(err)
		}
		pb := pngBuf.Bytes()
		var ico bytes.Buffer
		// ICONDIR header (6 bytes) + 1 ICONDIRENTRY (16 bytes) + PNG payload
		_ = binary.Write(&ico, binary.LittleEndian, uint16(0)) // reserved
		_ = binary.Write(&ico, binary.LittleEndian, uint16(1)) // type=ICO
		_ = binary.Write(&ico, binary.LittleEndian, uint16(1)) // count=1
		ico.Write([]byte{0, 0, 0, 0})                          // 256x256, 0 colors, reserved
		_ = binary.Write(&ico, binary.LittleEndian, uint16(1)) // planes
		_ = binary.Write(&ico, binary.LittleEndian, uint16(32))
		_ = binary.Write(&ico, binary.LittleEndian, uint32(len(pb)))
		_ = binary.Write(&ico, binary.LittleEndian, uint32(22)) // offset
		ico.Write(pb)
		if err := os.WriteFile(*icoOut, ico.Bytes(), 0o644); err != nil {
			panic(err)
		}
	}
}
