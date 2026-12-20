"""Run with a verified Gitea binary. Create only local disposable test data."""

import base64
import json
import os
from pathlib import Path
import secrets
import shutil
import socket
import subprocess
import sys
import tempfile
import time
from urllib.error import HTTPError
from urllib.request import Request, build_opener, ProxyHandler

ROOT = Path(__file__).resolve().parents[1]
CLIENT = build_opener(ProxyHandler({}))


def basic(user, password):
    return "Basic " + base64.b64encode((user + ":" + password).encode()).decode()


def private_test(url, owner, contributor, repo, git, env):
    def api(path, auth, method="GET", data=None):
        headers = {"Content-Type": "application/json"}
        if auth:
            headers["Authorization"] = auth
        req = Request(url + "/api/v1/" + path, method=method, headers=headers,
                      data=json.dumps(data).encode() if data is not None else None)
        with CLIENT.open(req, timeout=30) as response:
            result = response.read()
            return json.loads(result) if result else None

    base = "repos/fixture/test-repo"
    try:
        api(base, None)
    except HTTPError as error:
        if error.code not in (401, 403, 404):
            raise
        print("Anonymous private read refused", error.code, flush=True)
    else:
        raise RuntimeError("Expected a private repository")
    if not api(base, owner)["private"]:
        raise RuntimeError("Repository is not private")
    api(base + "/collaborators/contributor", owner, "PUT", {"permission": "read"})
    fork = api(base + "/forks", contributor, "POST", {})
    if not fork["fork"] or not fork["private"] or fork["parent"]["full_name"] != "fixture/test-repo":
        raise RuntimeError("Expected a private fork")
    git("checkout", "-qb", "feature")
    file = repo / "Jenkinsfile"
    file.write_bytes(file.read_bytes().replace(b"TARGET", b"FORK_ONLY"))
    git("commit", "-qam", "Different parameters in the fork")
    env["GIT_CONFIG_VALUE_0"] = "Authorization: " + contributor
    git("push", "-q", url + "/contributor/test-repo.git", "feature")
    pr = api(base + "/pulls", contributor, "POST",
             {"base": "main", "head": "contributor:feature", "title": "Review fork parameters"})
    if pr["head"]["repo"]["full_name"] != "contributor/test-repo" or pr["number"] != 1:
        raise RuntimeError("Unexpected fork source")
    print("Verified private fork and open pull request 1", flush=True)
    token = api("users/fixture/tokens", owner, "POST",
                {"name": "jenkins-fixture", "scopes": ["read:repository", "read:user", "read:issue", "read:organization"]})
    # Only a disposable, read-scoped token goes to the child process. Never pass it on the command line.
    child = dict(os.environ, DISCOVERY_TEST_URL=url, DISCOVERY_TEST_TOKEN=token["sha1"])
    maven = shutil.which("mvn")
    if not maven:
        raise RuntimeError("Maven not found")
    result = subprocess.run([maven, "-s", "settings.xml", "-B", "-ntp", "-Pproviders",
                             "-Dtest=ProviderTest#privateFork", "test"], cwd=ROOT, env=child,
                            stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
    secret = token["sha1"].encode()
    reports = ROOT / "target/surefire-reports"
    if secret in result.stdout or any(secret in f.read_bytes() for f in reports.glob("*") if f.is_file()):
        raise RuntimeError("Disposable credential found in test output. Keep reports private.")
    sys.stdout.buffer.write(result.stdout)
    result.check_returncode()
    print("Disposable token absent from Maven output and test reports", flush=True)


def run(home, binary, count):
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        port = sock.getsockname()[1]
    url = f"http://127.0.0.1:{port}"
    config = home / "app.ini"
    config.write_text(f"""RUN_MODE = prod
[security]
INSTALL_LOCK = true
SECRET_KEY = {secrets.token_hex(32)}
INTERNAL_TOKEN = {secrets.token_hex(32)}
[server]
DOMAIN = 127.0.0.1
ROOT_URL = {url}/
HTTP_ADDR = 127.0.0.1
HTTP_PORT = {port}
DISABLE_SSH = true
OFFLINE_MODE = true
[database]
DB_TYPE = sqlite3
PATH = {(home/'db.sqlite').as_posix()}
[service]
DISABLE_REGISTRATION = true
[actions]
ENABLED = false
[repository]
DEFAULT_BRANCH = main
ROOT = {(home/'repos').as_posix()}
[log]
LEVEL = Warn
""", encoding="utf8")
    command = [binary, "--work-path", str(home), "--config", str(config)]
    env = dict(os.environ, HOME=str(home), USERPROFILE=str(home), GIT_CONFIG_GLOBAL=str(home / "gitconfig"),
               GIT_CONFIG_COUNT="0", GIT_TERMINAL_PROMPT="0", NO_PROXY="127.0.0.1")
    def create_user(name):
        # Ask Gitea to generate disposable credentials. Keep them out of argv and logs.
        args = ["admin", "user", "create", "--username", name, "--random-password",
                "--random-password-length", "36", "--email", name + "@example.invalid",
                "--must-change-password=false"]
        result = subprocess.run(command + args, cwd=home, env=env, check=True,
                                capture_output=True, text=True)
        prefix = "generated random password is '"
        for line in result.stdout.splitlines():
            if line.startswith(prefix) and line.endswith("'"):
                return basic(name, line[len(prefix):-1])
        raise RuntimeError("Unsupported Gitea user creation output")

    subprocess.run(command + ["migrate"], cwd=home, env=env, check=True, stdout=subprocess.DEVNULL)
    auth = create_user("fixture")
    private = count is None
    if private:
        other = create_user("contributor")
    process = subprocess.Popen(command + ["web"], cwd=home, env=env)
    try:
        for _ in range(100):
            if process.poll() is not None:
                raise RuntimeError("Gitea stopped during startup")
            try:
                with CLIENT.open(url + "/api/v1/version", timeout=2) as response:
                    print("Gitea",json.load(response), flush=True)
                break
            except OSError:
                time.sleep(.2)
        req = Request(url+"/api/v1/user/repos",data=json.dumps({"name":"test-repo","default_branch":"main","private":private}).encode(),
                      headers={"Authorization":auth, "Content-Type":"application/json"})
        with CLIENT.open(req,timeout=30) as response:
            assert response.status == 201
        repo = home / "seed"
        repo.mkdir()
        def git(*args, data=None):
            return subprocess.run(["git","-c","user.name=Fixture","-c","user.email=fixture@example.invalid",*args],
                                  input=data,stdout=subprocess.PIPE,check=True,cwd=repo,env=env).stdout
        git("init","-q","-b","main")
        (repo/"Jenkinsfile").write_bytes((ROOT/"examples/Jenkinsfile").read_bytes())
        git("add","Jenkinsfile")
        git("commit","-qm","Defaults")
        refs = "".join(f"create refs/heads/release/{i:04} HEAD\n" for i in range(1,count or 1))
        git("update-ref","--stdin",data=refs.encode())
        remote = url+"/fixture/test-repo.git"
        env.update(GIT_CONFIG_COUNT="1", GIT_CONFIG_KEY_0="http.extraHeader",
                   GIT_CONFIG_VALUE_0="Authorization: "+auth)
        git("push","-q",remote,"--all")
        if private:
            private_test(url, auth, other, repo, git, env)
            return
        print(f"Ready {url} branches={count}",flush=True)
        def change():
            file=repo/"Jenkinsfile"
            file.write_bytes(file.read_bytes().replace(b"staging",b"reviewed"))
            git("commit","-qam","New default")
            git("push","-q",remote,"main")
        state = ROOT/"target"
        state.mkdir(exist_ok=True)
        marker = state/"fixture-url"
        trigger = state/"change-branch"
        trigger.unlink(missing_ok=True)
        marker.write_text(url, encoding="ascii")
        try:
            for _ in range(7200):
                if not marker.exists():
                    return
                if trigger.exists():
                    change()
                    trigger.unlink()
                    print("Updated main", flush=True)
                time.sleep(.25)
        finally:
            marker.unlink(missing_ok=True)
    finally:
        process.terminate()
        process.wait(20)


if __name__ == "__main__":
    with tempfile.TemporaryDirectory(prefix="jpd-gitea-") as temp:
        run(Path(temp), str(Path(sys.argv[1]).resolve(strict=True)),None if sys.argv[2] == "private" else int(sys.argv[2]))
