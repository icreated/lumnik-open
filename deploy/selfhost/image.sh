# shellcheck shell=bash
# Sourced by up.sh: what to do when the hub's image cannot be pulled (#2847).

# advise_on_pull — on an ARM machine, an image built for linux/amd64 only has no manifest to pull: the private Pro
# image, and the public one before 1.26.0. A login changes nothing there.
advise_on_pull() {
  if [[ "$(docker version --format '{{.Server.Arch}}' 2>/dev/null)" == arm64 ]]; then
    echo "!! image pull failed. This machine is ARM. If Docker says 'no matching manifest', the image is linux/amd64 only:" >&2
    echo "   use --build to compile it for this machine, or, on a Mac, let Docker Desktop emulate it:" >&2
    echo "   DOCKER_DEFAULT_PLATFORM=linux/amd64 ./deploy/selfhost/up.sh" >&2
    echo "   If Docker says 'denied', the image is private: docker login ghcr.io" >&2
  else
    echo "!! image pull failed — if the ghcr image is private run 'docker login ghcr.io', or use --build to compile from source" >&2
  fi
}
