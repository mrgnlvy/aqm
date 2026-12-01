#!/usr/bin/env bash
# Build aqm_blink.uf2 for the ADM840BOOT (Adafruit UF2) bootloader.
# Needs: arm-none-eabi-gcc, python3, uf2conv.py (github.com/microsoft/uf2/utils)
set -euo pipefail
cd "$(dirname "$0")"
UF2CONV="${UF2CONV:-uf2conv.py}"

arm-none-eabi-gcc -mcpu=cortex-m4 -mthumb -mfloat-abi=soft \
  -Os -g -std=c11 -Wall -Wextra -Werror \
  -ffreestanding -fno-common -ffunction-sections -fdata-sections \
  -fno-tree-loop-distribute-patterns \
  -nostdlib -nostartfiles \
  -T nrf52840_s140v6.ld -Wl,--gc-sections -Wl,-Map=aqm_blink.map \
  -o aqm_blink.elf main.c

arm-none-eabi-objcopy -O binary aqm_blink.elf aqm_blink.bin
arm-none-eabi-objcopy -O ihex   aqm_blink.elf aqm_blink.hex
python3 "$UF2CONV" -c -f 0xADA52840 -b 0x26000 -o aqm_blink.uf2 aqm_blink.bin
arm-none-eabi-size aqm_blink.elf
