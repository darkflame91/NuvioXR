// P7.3: the "Camp projector" surroundings: a stylized night meadow with a projector screen, a campfire and a lake.
// camp_model draws the shapes, camp_director decides what moves and when, the shaders are in assets env/camp/.
#pragma once

#include <memory>

#include "env_scene.h"

namespace nuvioxr {
namespace env {

std::unique_ptr<EnvScene> CreateCampScene();

}  // namespace env
}  // namespace nuvioxr
