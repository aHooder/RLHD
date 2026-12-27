#pragma once

#include UBER_SCENE
#include ALLOW_DISCARD
#include WATER_PASS
#include DYNAMIC_MODEL

#if UBER_SCENE
    uniform bool sceneAllowDiscard;
    uniform bool sceneWaterPass;
    uniform bool sceneDynamicModel;
#else
    const bool sceneAllowDiscard = ALLOW_DISCARD != 0;
    const bool sceneWaterPass = WATER_PASS != 0;
    const bool sceneDynamicModel = DYNAMIC_MODEL != 0;
#endif
