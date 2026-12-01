#!/usr/bin/env python3
"""Post-build safety check for AQM firmware images.

The AQM board boots through the ADM840BOOT UF2 bootloader (Adafruit 0.11.0)
with the S140 6.1.1 SoftDevice at 0x1000-0x25FFF. That bootloader:
  * always starts the app at 0x26000, and
  * accepts UF2 writes anywhere from 0x1000 to 0xEA000,
so an image linked anywhere else would overwrite the SoftDevice and leave
the board needing an SWD probe. This script fails the build and deletes the
.uf2 unless the image is exactly where it has to be.

usage: check_aqm_image.py zephyr.elf zephyr.uf2 (run automatically by the aqm board)
"""
import os
import struct
import sys

from elftools.elf.elffile import ELFFile

APP_START = 0x26000
APP_END = 0xEA000            # bootloader rejects UF2 writes at/above this
RAM_START, RAM_END = 0x20000000, 0x20040000
FAMILY_NRF52840 = 0xADA52840


def fail(msg, uf2_path):
    if os.path.exists(uf2_path):
        os.remove(uf2_path)
    sys.exit(f"\nAQM IMAGE CHECK FAILED: {msg}\n"
             f"{os.path.basename(uf2_path)} was deleted so it can't be flashed.\n"
             "The app must be linked at 0x26000 (zephyr,code-partition in the "
             "aqm board devicetree; with nRF Connect SDK also check pm_static.yml).\n")


def check_elf(path, uf2):
    with open(path, 'rb') as f:
        elf = ELFFile(f)
        symtab = elf.get_section_by_name('.symtab')
        vt = symtab.get_symbol_by_name('_vector_table') if symtab else None
        if not vt:
            fail("no _vector_table symbol in the ELF", uf2)
        if vt[0]['st_value'] != APP_START:
            fail(f"vector table at {vt[0]['st_value']:#x}, expected {APP_START:#x}", uf2)
        for seg in elf.iter_segments():
            if seg['p_type'] != 'PT_LOAD' or seg['p_filesz'] == 0:
                continue
            lo, hi = seg['p_paddr'], seg['p_paddr'] + seg['p_filesz']
            if not (APP_START <= lo and hi <= APP_END):
                fail(f"flash contents at {lo:#x}-{hi:#x} fall outside "
                     f"{APP_START:#x}-{APP_END:#x}", uf2)


def check_uf2(path):
    if not os.path.exists(path):
        fail("zephyr.uf2 was not generated (CONFIG_BUILD_OUTPUT_UF2=y?)", path)
    data = open(path, 'rb').read()
    if not data or len(data) % 512:
        fail("UF2 file has a bad size", path)
    mem = {}
    for i in range(0, len(data), 512):
        blk = data[i:i + 512]
        m0, m1, flags, addr, size, bno, nblk, fam = struct.unpack('<8I', blk[:32])
        (mend,) = struct.unpack('<I', blk[508:])
        if (m0, m1, mend) != (0x0A324655, 0x9E5D5157, 0x0AB16F30):
            fail(f"block {i // 512}: bad UF2 magic", path)
        if not flags & 0x2000 or fam != FAMILY_NRF52840:
            fail(f"block {i // 512}: family {fam:#x}, expected {FAMILY_NRF52840:#x}", path)
        if size != 256 or addr & 0xFF:
            fail(f"block {i // 512}: payload {size} at {addr:#x} not 256-byte aligned", path)
        if not (APP_START <= addr and addr + 256 <= APP_END):
            fail(f"block {i // 512} targets {addr:#x}, outside "
                 f"{APP_START:#x}-{APP_END:#x}", path)
        mem[addr] = blk[32:32 + size]
    if min(mem) != APP_START:
        fail(f"first UF2 block at {min(mem):#x}, expected {APP_START:#x}", path)
    sp, reset = struct.unpack('<II', mem[APP_START][:8])
    end = max(mem) + 256
    if not (RAM_START < sp <= RAM_END):
        fail(f"initial stack pointer {sp:#x} is not in RAM", path)
    if not (reset & 1 and APP_START <= (reset & ~1) < end):
        fail(f"reset vector {reset:#x} is not a Thumb address inside the image", path)
    return len(mem), end


def main():
    elf_path, uf2_path = sys.argv[1], sys.argv[2]
    check_elf(elf_path, uf2_path)
    nblocks, end = check_uf2(uf2_path)
    print(f"AQM image check OK: {nblocks} UF2 blocks, {APP_START:#x}-{end:#x}, "
          f"family {FAMILY_NRF52840:#x}")


if __name__ == '__main__':
    main()
