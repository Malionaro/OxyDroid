#pragma once
#include <stdint.h>

/* The device's side of the Steam bridge (steam_bridge.c). Without a bridge all of these say "nothing". */

/* Waits a moment for a bridge that is connecting, so the game starts with the real account. */
void vd_bridge_wait(void);
/* The signed-in account on the PC, 0 / NULL without one. */
uint64_t vd_bridge_steam_id(void);
const char* vd_bridge_persona(void);
/* The oldest callback from the PC, kept until vd_bridge_free_callback; 0 = none. */
int vd_bridge_callback(int32_t* id, void** data, int32_t* size);
int vd_bridge_free_callback(void);
/* The answer of an asynchronous Steam call. */
uint8_t vd_bridge_call_result(uint64_t call, void* out, int32_t size, int32_t callback, uint8_t* failed);
