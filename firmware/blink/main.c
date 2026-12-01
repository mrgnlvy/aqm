/*
 * AQM board - hello world blink + soft power switch (bare metal, no SDK)
 *
 * Target : nRF52840 on the AQM board
 * Loader : Adafruit UF2 bootloader 0.11.0 (ADM840BOOT) + S140 6.1.1 SoftDevice
 *          -> app is linked at 0x26000 (right after the SoftDevice). The
 *             SoftDevice is never enabled here.
 *
 * POWER_SW (P0.31) is a plain GPIO button to GND, so "power" is done in
 * firmware with nRF52 System OFF (chip draws < 1 uA; the board's other loads
 * on VDDH/VBAT are not switched by this).
 *
 *   ON  : blue LED (P0.15) blinks at 1 Hz
 *   ON  -> hold >= 1 s (LED goes solid) and release  -> OFF
 *   ON  -> keep holding to 5 s                       -> UF2 bootloader (drive)
 *   OFF -> hold >= 1 s (LED comes on)                -> ON
 *          (short bumps, or plugging in USB, wake the chip for a moment and
 *           it goes straight back to OFF)
 *   any CPU fault                                    -> UF2 bootloader
 *
 * The bootloader has no working reset/DFU button on this board, so the 5 s
 * hold is the way back to the ADM840BOOT drive. Keep it in future firmware.
 *
 * One-time bring-up: the chip runs in high-voltage mode (VDDH from the
 * BQ24075, VDD_NRF from REG0). REG0 defaults to 1.8 V, so if UICR.REGOUT0 is
 * still at its factory default it is set to 3.3 V and the chip resets once.
 */
#include <stdbool.h>
#include <stdint.h>

#define REG(addr) (*(volatile uint32_t *)(addr))

/* ---- nRF52840 peripherals (Product Specification v1.x) ---------------- */
/* GPIO P0 */
#define P0_BASE             0x50000000UL
#define P0_OUTSET           REG(P0_BASE + 0x508)
#define P0_OUTCLR           REG(P0_BASE + 0x50C)
#define P0_IN               REG(P0_BASE + 0x510)
#define P0_PIN_CNF(n)       REG(P0_BASE + 0x700 + 4u * (n))

#define PIN_CNF_DIR_OUTPUT       (1u << 0)
#define PIN_CNF_INPUT_DISCONNECT (1u << 1)
#define PIN_CNF_PULL_UP          (3u << 2)
#define PIN_CNF_SENSE_LOW        (3u << 16)

/* POWER */
#define POWER_BASE          0x40000000UL
#define POWER_RESETREAS     REG(POWER_BASE + 0x400)
#define POWER_SYSTEMOFF     REG(POWER_BASE + 0x500)
#define POWER_GPREGRET      REG(POWER_BASE + 0x51C)
#define POWER_MAINREGSTATUS REG(POWER_BASE + 0x640)
#define MAINREGSTATUS_HIGH  (1u << 0)
#define RESETREAS_OFF       (1u << 16)  /* woke from System OFF by GPIO DETECT */
#define RESETREAS_VBUS      (1u << 20)  /* woke from System OFF by USB VBUS */

/* NVMC */
#define NVMC_BASE           0x4001E000UL
#define NVMC_READY          REG(NVMC_BASE + 0x400)
#define NVMC_CONFIG         REG(NVMC_BASE + 0x504)
#define NVMC_CONFIG_REN     0u
#define NVMC_CONFIG_WEN     1u

/* UICR */
#define UICR_REGOUT0        REG(0x10001304UL)
#define REGOUT0_VOUT_MSK    0x7u
#define REGOUT0_VOUT_3V3    5u
#define REGOUT0_VOUT_DEFAULT 7u

/* ---- Cortex-M4 core ---------------------------------------------------- */
#define SYST_CSR            REG(0xE000E010UL)
#define SYST_RVR            REG(0xE000E014UL)
#define SYST_CVR            REG(0xE000E018UL)
#define SYST_CSR_ENABLE     (1u << 0)
#define SYST_CSR_CLKSOURCE  (1u << 2)   /* processor clock (64 MHz) */
#define SYST_CSR_COUNTFLAG  (1u << 16)  /* cleared on read */

#define SCB_VTOR            REG(0xE000ED08UL)
#define SCB_AIRCR           REG(0xE000ED0CUL)
#define AIRCR_SYSRESETREQ   ((0x05FAu << 16) | (1u << 2))

/* ---- Board ------------------------------------------------------------- */
#define LED_PIN             15u     /* BLUE_LED, D3 anode, active high */
#define BTN_PIN             31u     /* POWER_SW, to GND + C28, no ext. pull-up */
#define LED_MASK            (1u << LED_PIN)
#define BTN_MASK            (1u << BTN_PIN)

#define CORE_CLOCK_HZ       64000000u
#define BLINK_PERIOD_MS     1000u
#define BTN_SETTLE_MS       20u     /* C28 100 nF charging through ~13k pull-up */
#define POWER_HOLD_MS       1000u   /* hold to turn on / arm turn-off */
#define BOOTLOADER_HOLD_MS  5000u   /* hold to reboot into the UF2 drive */
#define RELEASE_DEBOUNCE_MS 50u     /* clean release needed before System OFF */

/* Adafruit nRF52 bootloader: GPREGRET magic that boots into UF2 (drive) mode */
#define DFU_MAGIC_UF2_RESET 0x57u

#define APP_START_ADDR      0x00026000UL

/* ------------------------------------------------------------------------ */

static inline void dsb(void) { __asm volatile ("dsb 0xF" ::: "memory"); }
static inline void isb(void) { __asm volatile ("isb 0xF" ::: "memory"); }

static void __attribute__((noreturn)) system_reset(void)
{
    dsb();
    SCB_AIRCR = AIRCR_SYSRESETREQ;
    dsb();
    for (;;) { }
}

/* Reboot into the UF2 bootloader so the ADM840BOOT drive shows up again. */
static void __attribute__((noreturn)) enter_uf2_bootloader(void)
{
    __asm volatile ("cpsid i" ::: "memory");
    P0_OUTCLR = LED_MASK;
    POWER_GPREGRET = DFU_MAGIC_UF2_RESET;
    system_reset();
}

static void nvmc_wait_ready(void)
{
    while (NVMC_READY == 0u) { }
}

/* REG0 in high-voltage mode defaults to 1.8 V. Set it to 3.3 V once. */
static void ensure_vdd_3v3(void)
{
    if ((POWER_MAINREGSTATUS & MAINREGSTATUS_HIGH) == 0u) {
        return;                     /* not VDDH-powered: REGOUT0 unused */
    }
    if ((UICR_REGOUT0 & REGOUT0_VOUT_MSK) != REGOUT0_VOUT_DEFAULT) {
        return;                     /* already configured: never touch it */
    }

    uint32_t const wanted = (UICR_REGOUT0 & ~REGOUT0_VOUT_MSK) | REGOUT0_VOUT_3V3;

    nvmc_wait_ready();
    NVMC_CONFIG = NVMC_CONFIG_WEN;
    nvmc_wait_ready();
    UICR_REGOUT0 = wanted;          /* 111b -> 101b: only clears bits, no erase */
    nvmc_wait_ready();
    NVMC_CONFIG = NVMC_CONFIG_REN;
    nvmc_wait_ready();

    /* Only reset if the write stuck, so a failed write can't boot-loop. */
    if ((UICR_REGOUT0 & REGOUT0_VOUT_MSK) == REGOUT0_VOUT_3V3) {
        system_reset();
    }
}

static void systick_start_1ms(void)
{
    SYST_CSR = 0u;
    SYST_RVR = (CORE_CLOCK_HZ / 1000u) - 1u;
    SYST_CVR = 0u;                  /* also clears COUNTFLAG */
    SYST_CSR = SYST_CSR_CLKSOURCE | SYST_CSR_ENABLE;   /* no interrupt */
}

static void wait_1ms(void)
{
    while ((SYST_CSR & SYST_CSR_COUNTFLAG) == 0u) { }
}

static bool button_pressed(void)
{
    return (P0_IN & BTN_MASK) == 0u;            /* active low */
}

static void led(bool on)
{
    if (on) {
        P0_OUTSET = LED_MASK;
    } else {
        P0_OUTCLR = LED_MASK;
    }
}

/* Soft power-off: nRF52 System OFF, woken by POWER_SW going low.
 * Waking is a full reset (bootloader -> app with RESETREAS.OFF set). */
static void __attribute__((noreturn)) power_off(void)
{
    led(false);

    /* Wait for a clean release so contact bounce can't wake us right back up
     * (System OFF wakes immediately if the SENSE condition is already met).
     * Still honour the bootloader hold in case the button is held down. */
    uint32_t released_ms = 0u;
    uint32_t held_ms = 0u;
    while (released_ms < RELEASE_DEBOUNCE_MS) {
        wait_1ms();
        if (button_pressed()) {
            released_ms = 0u;
            if (++held_ms >= BOOTLOADER_HOLD_MS) {
                enter_uf2_bootloader();
            }
        } else {
            released_ms++;
            held_ms = 0u;
        }
    }

    P0_PIN_CNF(BTN_PIN) = PIN_CNF_PULL_UP | PIN_CNF_SENSE_LOW;
    SYST_CSR = 0u;
    dsb();
    POWER_SYSTEMOFF = 1u;
    dsb();
    for (;;) {                      /* only reached in debug (emulated OFF) */
        __asm volatile ("wfe");
    }
}

int main(void)
{
    /* Read, then clear (write 1 to clear) - the bootloader leaves this to the app. */
    uint32_t const resetreas = POWER_RESETREAS;
    POWER_RESETREAS = 0xFFFFFFFFu;
    bool const woke_from_off = (resetreas & (RESETREAS_OFF | RESETREAS_VBUS)) != 0u;

    ensure_vdd_3v3();

    led(false);
    P0_PIN_CNF(LED_PIN) = PIN_CNF_DIR_OUTPUT | PIN_CNF_INPUT_DISCONNECT;
    P0_PIN_CNF(BTN_PIN) = PIN_CNF_PULL_UP;      /* input, buffer connected */

    systick_start_1ms();
    for (uint32_t i = 0u; i < BTN_SETTLE_MS; i++) {
        wait_1ms();
    }

    uint32_t held_ms = 0u;

    if (woke_from_off) {
        /* Turning on needs a deliberate 1 s hold: pocket bumps and USB
         * plug-in (VBUS wake) just go back to sleep. */
        while (held_ms < POWER_HOLD_MS) {
            if (!button_pressed()) {
                power_off();
            }
            wait_1ms();
            held_ms++;
        }
    }

    /* A hold that started before we were running (e.g. the power-on hold)
     * must be released before it can arm power-off. It still counts toward
     * the bootloader hold, so OFF -> hold 5 s -> drive works too. */
    bool wait_for_release = button_pressed();
    uint32_t phase_ms = 0u;

    for (;;) {
        bool const pressed = button_pressed();

        if (pressed) {
            if (++held_ms >= BOOTLOADER_HOLD_MS) {
                enter_uf2_bootloader();
            }
        } else {
            if (!wait_for_release && held_ms >= POWER_HOLD_MS) {
                power_off();
            }
            held_ms = 0u;
            wait_for_release = false;
        }

        bool const armed = pressed && !wait_for_release && held_ms >= POWER_HOLD_MS;
        led(armed || phase_ms < (BLINK_PERIOD_MS / 2u));   /* solid = "release to turn off" */

        phase_ms = (phase_ms + 1u) % BLINK_PERIOD_MS;
        wait_1ms();
    }
}

/* ---- Startup ----------------------------------------------------------- */
extern uint32_t _sidata, _sdata, _edata, _sbss, _ebss, _estack;

void Reset_Handler(void);
void Fault_Handler(void);

void __attribute__((noreturn, used)) c_startup(void)
{
    /* Point exceptions straight at our table instead of relying on the
     * MBR/SoftDevice forwarding state in RAM. */
    SCB_VTOR = APP_START_ADDR;
    dsb();
    isb();

    volatile uint32_t *src = &_sidata;
    volatile uint32_t *dst = &_sdata;
    while (dst < &_edata) { *dst++ = *src++; }
    for (dst = &_sbss; dst < &_ebss; ) { *dst++ = 0u; }

    (void)main();
    for (;;) { }
}

void __attribute__((naked, noreturn)) Reset_Handler(void)
{
    __asm volatile (
        "cpsid i            \n"   /* no interrupts are used */
        "ldr   r0, =_estack \n"
        "msr   msp, r0      \n"
        "b     c_startup    \n"
    );
}

/* NMI, all faults, and any unexpected exception: go back to the bootloader. */
void Fault_Handler(void)
{
    enter_uf2_bootloader();
}

#define F Fault_Handler
__attribute__((section(".vectors"), used))
void (* const vector_table[16 + 48])(void) = {
    (void (*)(void))(&_estack),     /*  0 initial SP */
    Reset_Handler,                  /*  1 Reset */
    F, F, F, F, F, F, F, F, F, F, F, F, F, F,          /*  2..15 core exceptions */
    F, F, F, F, F, F, F, F, F, F, F, F, F, F, F, F,    /* IRQ  0..15 */
    F, F, F, F, F, F, F, F, F, F, F, F, F, F, F, F,    /* IRQ 16..31 */
    F, F, F, F, F, F, F, F, F, F, F, F, F, F, F, F,    /* IRQ 32..47 */
};
#undef F
