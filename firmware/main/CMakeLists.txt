idf_component_register(
    SRCS "main.c" "platform.cpp" "wiimote.cpp" "out.cpp"
    INCLUDE_DIRS "."
    REQUIRES "bluepad32" "btstack" "esp_driver_gpio" "esp_driver_uart" "esp_timer")

# ./build.sh passes -DLED_PIN=<gpio> (default 2)
if(DEFINED LED_PIN)
    target_compile_definitions(${COMPONENT_LIB} PRIVATE LED_PIN=${LED_PIN})
endif()
