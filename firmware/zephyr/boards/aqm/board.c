/*
 * AQM air-quality keychain - early board init
 *
 * The nRF52840 runs in high-voltage mode (VDDH from the BQ24075, VDD_NRF
 * from REG0). REG0 defaults to 1.8 V, which is too low for the blue LED and
 * the sensors on VDD_NRF, so set UICR.REGOUT0 to 3.3 V once. Same approach
 * as Zephyr's nrf52840dongle board.
 */

#include <zephyr/init.h>
#include <hal/nrf_power.h>

void board_early_init_hook(void)
{
	if (nrf_power_mainregstatus_get(NRF_POWER) != NRF_POWER_MAINREGSTATUS_HIGH) {
		return;
	}
	if ((NRF_UICR->REGOUT0 & UICR_REGOUT0_VOUT_Msk) !=
	    (UICR_REGOUT0_VOUT_DEFAULT << UICR_REGOUT0_VOUT_Pos)) {
		return; /* already configured: never touch it */
	}

	NRF_NVMC->CONFIG = NVMC_CONFIG_WEN_Wen << NVMC_CONFIG_WEN_Pos;
	while (NRF_NVMC->READY == NVMC_READY_READY_Busy) {
	}

	/* 111b -> 101b only clears a bit, so no erase is needed */
	NRF_UICR->REGOUT0 = (NRF_UICR->REGOUT0 & ~((uint32_t)UICR_REGOUT0_VOUT_Msk)) |
			    (UICR_REGOUT0_VOUT_3V3 << UICR_REGOUT0_VOUT_Pos);
	while (NRF_NVMC->READY == NVMC_READY_READY_Busy) {
	}

	NRF_NVMC->CONFIG = NVMC_CONFIG_WEN_Ren << NVMC_CONFIG_WEN_Pos;
	while (NRF_NVMC->READY == NVMC_READY_READY_Busy) {
	}

	/* Takes effect after reset. Only reset if the write stuck, so a failed
	 * write can't cause a reset loop.
	 */
	if ((NRF_UICR->REGOUT0 & UICR_REGOUT0_VOUT_Msk) ==
	    (UICR_REGOUT0_VOUT_3V3 << UICR_REGOUT0_VOUT_Pos)) {
		NVIC_SystemReset();
	}
}
