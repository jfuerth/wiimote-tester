// Wiimote / MotionPlus tester dongle firmware entry point.
#include <btstack_port_esp32.h>
#include <btstack_run_loop.h>
#include <uni.h>

#include "sdkconfig.h"

struct uni_platform* tester_platform(void);

int app_main(void) {
    btstack_init();
    uni_platform_set_custom(tester_platform());
    uni_init(0, NULL);
    btstack_run_loop_execute();  // does not return
    return 0;
}
