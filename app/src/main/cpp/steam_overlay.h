#pragma once
#include <stdint.h>

#define VD_RICH_PRESENCE_JOIN_REQUESTED 337   /* GameRichPresenceJoinRequested_t::k_iCallback */

/* GameRichPresenceJoinRequested_t */
typedef struct { uint64_t friend_id; char connect[256]; } vd_RichPresenceJoin_t;

/* The friend picked in the launcher's friends window since the last call; 0 = none. */
int vd_overlay_take_join(vd_RichPresenceJoin_t* out);
