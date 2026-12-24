// P7.1 general scene made of baked meshes (the two theaters and the debug test room), see mesh_scene.cpp and
// xr-scripts/env_convert.py for the file format.
#pragma once

#include <memory>

#include "env_scene.h"

namespace nuvioxr {
namespace env {

std::unique_ptr<EnvScene> CreateMeshScene();

}  // namespace env
}  // namespace nuvioxr
