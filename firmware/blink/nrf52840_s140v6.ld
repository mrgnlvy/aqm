/* nRF52840 app linked after S140 6.1.1, below the Adafruit UF2 bootloader.
 *   0x00000000 MBR
 *   0x00001000 S140 6.1.1 SoftDevice (ends at 0x26000)
 *   0x00026000 application            <-- this image
 *   0x000EA000 bootloader app-data / bootloader (do not touch)
 * RAM starts above the SoftDevice/bootloader-reserved area; the SoftDevice is
 * never enabled by this firmware.
 */
MEMORY
{
  FLASH (rx)  : ORIGIN = 0x00026000, LENGTH = 0x000EA000 - 0x00026000
  RAM   (rwx) : ORIGIN = 0x20008000, LENGTH = 0x20040000 - 0x20008000
}

ENTRY(Reset_Handler)

SECTIONS
{
  .text :
  {
    KEEP(*(.vectors))
    *(.text*)
    *(.rodata*)
    . = ALIGN(4);
  } > FLASH

  .data :
  {
    _sdata = .;
    *(.data*)
    . = ALIGN(4);
    _edata = .;
  } > RAM AT > FLASH
  _sidata = LOADADDR(.data);

  .bss (NOLOAD) :
  {
    _sbss = .;
    *(.bss*)
    *(COMMON)
    . = ALIGN(4);
    _ebss = .;
  } > RAM

  _estack = ORIGIN(RAM) + LENGTH(RAM);

  /DISCARD/ : { *(.ARM.exidx*) *(.ARM.extab*) *(.comment) }
}

ASSERT(ADDR(.text) == 0x00026000, "vector table must be at 0x26000")
