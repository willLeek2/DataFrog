# DataFrog 单体应用镜像构建脚本。在仓库根目录执行：bash datafrog-server/docker_build.sh [IMAGE_TAG]
# 自包含两步：先 ./mvnw 构建 jar（Dockerfile 拷的是预构建产物），再 docker build。
# 机器上无需安装特定版本 Maven，Wrapper 会自动下载固定版本的 Maven；JDK 需要 17（JAVA_HOME 或 PATH）。
set -e

USE_PROXY=${USE_PROXY:-1}

if [ "$USE_PROXY" = "1" ] || [ "$USE_PROXY" = "true" ]; then
  export https_proxy=http://127.0.0.1:7890 http_proxy=http://127.0.0.1:7890 all_proxy=socks5://127.0.0.1:7890
  PROXY_ARGS="--build-arg http_proxy=$http_proxy --build-arg https_proxy=$https_proxy"
else
  unset https_proxy http_proxy all_proxy
  PROXY_ARGS=""
fi

REPO_ROOT="$(cd "$(dirname "$0")/.." && pwd)"

# lane-spi、agentApi、frontendApi 都是 alphafrog-micro 的 SNAPSHOT 模块，只安装到本机 Maven 仓库。
# 构建机上若找得到 alphafrog-micro 源码副本，先安装这些模块，再打包本仓库。
install_lane_spi_from_alphafrog_src() {
  local candidates=()
  if [ -n "${ALPHAFROG_SRC:-}" ]; then
    candidates+=("${ALPHAFROG_SRC}")
  fi
  candidates+=(
    "/srv/alphafrog-beta/var/src/alphafrog-micro"
    "$REPO_ROOT/../alphafrog-micro"
    "$REPO_ROOT/../alphafrog"
  )
  local src
  for src in "${candidates[@]}"; do
    if [ -f "$src/lane-spi/pom.xml" ]; then
      echo "docker_build: installing world.willfrog:lane-spi,agentApi,frontendApi:1.0-SNAPSHOT from $src"
      (cd "$src" && mvn -pl lane-spi,agentApi,frontendApi -am install -DskipTests)
      return 0
    fi
  done
  echo "docker_build: alphafrog-micro source not found; package will use the local Maven repository" >&2
  return 0
}

# 第一步：构建 jar。SKIP_PACKAGE=1 跳过（调用方已构建过时使用）。
if [ "$SKIP_PACKAGE" != "1" ]; then
  install_lane_spi_from_alphafrog_src
  (cd "$REPO_ROOT" && ./mvnw -q package -DskipTests)
fi

# IMAGE_TAG 或第一个参数可覆盖产物标签，未设置时保持 :latest（与 alphafrog 各模块同一约定，
# Beta 接待命令按 IMAGE_TAG 区分主环境与泳道构建产物）。
IMAGE_TAG="${1:-${IMAGE_TAG:-datafrog-server:latest}}"
# 在仓库根目录执行本脚本，构建上下文为模块目录。
docker build $PROXY_ARGS -t "$IMAGE_TAG" "$REPO_ROOT/datafrog-server"
