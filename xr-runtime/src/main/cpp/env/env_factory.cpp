#include "env_scene.h"
#include "mesh_scene.h"

#if __has_include("camp_scene.h")
#include "camp_scene.h"
#define NUVIO_HAS_CAMP_SCENE 1
#endif

namespace nuvioxr {
namespace env {

std::unique_ptr<EnvScene> CreateEnvScene([[maybe_unused]] const std::string& name) {
#ifdef NUVIO_HAS_CAMP_SCENE
    if (name == "camp") return CreateCampScene();
#endif
    return CreateMeshScene();
}

}  // namespace env
}  // namespace nuvioxr
