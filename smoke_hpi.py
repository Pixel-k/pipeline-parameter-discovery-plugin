"""Boot a fresh local Jenkins with the packaged HPI and test dependencies."""

import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import time
import zipfile

OUT = Path(__file__).resolve().parent / "target"
LOG = OUT / "hpi-smoke.log"
PLUGIN = OUT / "pipeline-parameter-discovery.hpi"
INIT = """
import jenkins.model.Jenkins
import jenkins.branch.BranchProjectFactoryDescriptor
def j = Jenkins.get()
j.setSecurityRealm(new hudson.security.HudsonPrivateSecurityRealm(false))
def strategy = new hudson.security.FullControlOnceLoggedInAuthorizationStrategy()
strategy.setAllowAnonymousRead(false)
j.setAuthorizationStrategy(strategy)
j.setSlaveAgentPort(-1)
def result = new File(j.rootDir, "smoke.txt")
def p = j.pluginManager.getPlugin('pipeline-parameter-discovery')
try {
    assert p != null && p.active
    assert j.pluginManager.failedPlugins.empty
    def descriptors = j.getExtensionList(BranchProjectFactoryDescriptor.class)
    assert descriptors.find { it.clazz.name == 'io.jenkins.plugins.parameterdiscovery.DiscoveryFactory' }
    def c = p.classLoader.loadClass('io.jenkins.plugins.parameterdiscovery.DiscoveryFactory')
    assert c.getDeclaredConstructor().newInstance().trustedBranches == 'main, master'
    assert p.classLoader.getResource('io/jenkins/plugins/parameterdiscovery/DiscoveredParameters/contents.jelly') != null
    result.text = "PASS on Jenkins " + Jenkins.VERSION + " with plugin " + p.version
} catch(Throwable t) {
    result.text = "FAIL " + t.toString()
    t.printStackTrace()
}
"""


def prepare(home):
    plugins = home / "plugins"
    plugins.mkdir()
    dependencies = list((OUT / "test-classes/test-dependencies").glob("*.hpi"))
    if not dependencies:
        raise RuntimeError("Run mvn verify first")
    for artifact in [*dependencies, PLUGIN]:
        with zipfile.ZipFile(artifact) as archive:
            if archive.testzip():
                raise RuntimeError(f"Failed integrity check for {artifact}")
        shutil.copyfile(artifact, plugins / (artifact.stem + ".jpi"))
    init = home / "init.groovy.d"
    init.mkdir()
    (init / "smoke.groovy").write_text(INIT, encoding="utf8")


def verify(war, home):
    prepare(home)
    env = os.environ.copy()
    env["JENKINS_HOME"] = str(home)
    env.pop("JENKINS_OPTS", None)
    env.pop("CASC_JENKINS_CONFIG", None)
    java = Path(env["JAVA_HOME"]) / "bin" / ("java.exe" if os.name == "nt" else "java")
    cmd = [
        str(java),
        "-Xmx1200m",
        "-Djenkins.install.runSetupWizard=false",
        "-Dhudson.model.UpdateCenter.never=true",
        "-Dhudson.model.DownloadService.never=true",
        "-jar", str(war),
        "--httpListenAddress=127.0.0.1",
        "--httpPort=0",
        "--webroot=" + str(home / "expanded"),
    ]
    marker = home / "smoke.txt"
    with LOG.open("wb") as output:
        process = subprocess.Popen(cmd, env=env, stdout=output, stderr=subprocess.STDOUT, cwd=home)
        try:
            deadline = time.monotonic() + 180
            while process.poll() is None and time.monotonic() < deadline:
                if marker.exists() and b"Jenkins is fully up and running" in LOG.read_bytes():
                    result = marker.read_text(encoding="utf8")
                    print(result, flush=True)
                    if result.startswith("PASS"):
                        return
                    break
                time.sleep(0.5)
            raise RuntimeError(f"Plugin startup check failed. See {LOG}")
        finally:
            if process.poll() is None:
                process.terminate()
            try:
                process.wait(20)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait()


if __name__ == "__main__":
    if len(sys.argv) != 2:
        raise SystemExit("Usage: python smoke_hpi.py /path/to/jenkins.war")
    with tempfile.TemporaryDirectory(prefix="jpd-smoke-") as temp:
        verify(Path(sys.argv[1]).resolve(strict=True), Path(temp))
