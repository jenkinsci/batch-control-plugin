"""e2e-32 guide check (#220, report docs/reports/e2e-24.md "USER-GUIDE MySQL steps, run as written"): the steps of
docs/USER-GUIDE.md "MySQL and MariaDB targets", taken from the guide itself at run time and run as an administrator
would copy them, on the MySQL 8.4 and MariaDB 11.4 servers of compose.export.yml (fresh stack: no database `audit` yet).

usage: python r32/guide.py      rows: r32/out/guide.jsonl, shots: screenshots/run-32/R32G-*.png

What is taken from the guide (the code blocks and quoted answers of the section, parsed, so an edit of the guide is
what runs next time) and the only substitutions made, each a placeholder the guide names as one:
  * `audit-db.example.com` -> export-mysql / export-mariadb; `--user=root --password` -> the stack's administrator
    `dba` and its password on the command line (root may log in on the socket only here; a terminal would prompt);
  * `audit-db-ca.crt` is the stack's CA (r32/certs.sh), put under that name in the clients' working directory;
  * `203.0.113.10` -> the Jenkins container's address on the stack's network; `change-me` -> a fresh password;
  * the owner route uses the database `audit_owner` (the guide's `audit` is taken by the script route on the same
    server): the guide's owner block and the writer's 13 GRANT lines with `audit.` -> `audit_owner.`.
Each server's lines run with its own client, as the guide now writes them: MySQL 8.4's `mysql` and MariaDB 11.4's
`mariadb`, each in a container on the stack's network (removed at the end). The SQL blocks run with the same client
and the same TLS options as the guide's client line of that server.

Steps (section G): G1 the blocks are found; G2 the guide's claims checked before any table (MariaDB's default method,
a table grant needs the table); G3 CREATE DATABASE; G4 the bash block (unzip on the controller, the guide's sed, GNU
and BSD sed agree; the MariaDB file on MySQL fails as the guide says); G5 the client lines: with a wrong CA and with a
host name outside the certificate they fail and create nothing, as written they create the tables; G6 run again:
stops at the version row, changes nothing; G7 CREATE USER (MySQL; MariaDB ed25519 with INSTALL SONAME, also on a stock
MariaDB 11.4 without the plugin loaded) and the 13 GRANTs, SHOW GRANTS; G8 the targets in the browser with the
guide's field values and Test connection against the guide's answer table, saved; the owner route's four steps; G9
one approved run reaches bc_run in all four databases; G10 logger org.mariadb.jdbc: at FINE records without packet
content, at FINEST the packet dumps, never a password; Z cleanup.
"""
import json
import os
import pathlib
import platform
import re
import subprocess
import sys
import time

sys.path.insert(0, __file__.rsplit("/", 1)[0])
import lib  # noqa: E402
from lib import api, check, note, gv, Session  # noqa: E402

lib.LOGNAME[0] = "guide"
GUIDE = lib.ROOT / "docs" / "USER-GUIDE.md"
# each server's own client (the images of the stack's servers), a container on the stack network with /w as working dir
CLIENTS = {"mysql": (f"{lib.PREFIX}-guide-client-mysql", "mysql:8.4.13"),
           "mariadb": (f"{lib.PREFIX}-guide-client-mariadb", "mariadb:11.4.14")}
CA_NAME = "audit-db-ca.crt"
STOCK = f"{lib.PREFIX}-guide-stock-mariadb"
DBA, DBA_PW = "dba", "r32g-dba-" + lib.secret_token(9)
SERVERS = {"mysql": ("export-mysql", lib.MY, "utf8mb4_0900_bin"), "mariadb": ("export-mariadb", lib.MDB, "utf8mb4_nopad_bin")}
PAY = "r32g-pay"
MY_KIND = "Database (MySQL / MariaDB)"
S = {"pw": {}, "secrets": []}
LOGGER_KEY = "r32g.mariadb.handler"


# ---------------------------------------------------------------- the guide's text
def section():
    text = GUIDE.read_text(encoding="utf-8")
    a = text.index("### MySQL and MariaDB targets")
    b = text.index("### Webhook targets", a)
    return text[a:b], text[:a].count("\n") + 1


def blocks(sec, first_line):
    """[(language, code, line number of the opening fence in USER-GUIDE.md)]"""
    out = []
    for m in re.finditer(r"^```(\w*)\n(.*?)^```", sec, re.S | re.M):
        out.append((m.group(1), m.group(2), first_line + sec[:m.start()].count("\n")))
    return out


def guide_answers(sec):
    """The quoted answers of the section's answer table and of the owner paragraph."""
    rows = re.findall(r'^\| "(.+?)" \|', sec, re.M)
    owner = re.search(r'Test\s+connection\s+with\s+the\s+owner\s+says\s+"(.+?)"', sec, re.S)
    return rows, re.sub(r"\s+", " ", owner.group(1)) if owner else None


def bash_commands(code):
    """The bash block as [(label, command)]: the label is the comment line above (MySQL, MariaDB, ...)."""
    out, label, cur = [], "", ""
    for line in code.splitlines():
        if line.startswith("#"):
            label = line.lstrip("# ").strip()
            continue
        if not line.strip():
            continue
        cur += line.rstrip("\\").rstrip() + " " if line.endswith("\\") else line
        if not line.endswith("\\"):
            out.append((label, re.sub(r"\s+", " ", cur).strip()))
            cur = ""
    return out


def users_sql(code, flavour, host, pw, database="audit"):
    """The CREATE USER + GRANT block for `flavour`: MySQL takes the uncommented CREATE USER; MariaDB the commented
    lines under '-- MariaDB:' (INSTALL SONAME and the ed25519 CREATE USER), uncommented, instead of it."""
    lines = code.splitlines()
    alt, keep, in_mdb = [], [], False
    for line in lines:
        if line.startswith("-- MariaDB:"):
            in_mdb = True
            continue
        if in_mdb and line.startswith("--   "):
            alt.append(line[5:])
            continue
        in_mdb = False
        if line.startswith("--") or not line.strip():
            continue
        keep.append(line)
    if flavour == "mariadb" and alt:
        keep = alt + [l for l in keep if not l.startswith("CREATE USER")]
    sql = "\n".join(keep).replace("'203.0.113.10'", f"'{host}'").replace("'change-me'", f"'{pw}'")
    return sql.replace(" audit.", f" {database}.")


# ---------------------------------------------------------------- the mysql client (MySQL 8.4's) on the stack network
def network():
    return subprocess.run(["docker", "inspect", "-f", "{{range $k, $v := .NetworkSettings.Networks}}{{$k}}{{end}}",
                           lib.MY], capture_output=True, text=True).stdout.strip()


def jenkins_ip():
    return subprocess.run(["docker", "inspect", "-f", "{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}",
                           lib.CONTAINER], capture_output=True, text=True).stdout.strip()


def client_up():
    """Both clients, with the stack's CA as the guide's audit-db-ca.crt and a CA of nobody's as wrong-ca.crt in /w."""
    ca = subprocess.run(["docker", "exec", lib.MY, "cat", "/var/export-certs/ca.crt"], capture_output=True, text=True,
                        check=True).stdout
    tmp = lib.OUT / "guide-ca"
    tmp.mkdir(parents=True, exist_ok=True)
    subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-keyout", str(tmp / "wrong.key"),
                    "-out", str(tmp / "wrong-ca.crt"), "-days", "1", "-subj", "/CN=Not the stack CA"],
                   check=True, capture_output=True)
    wrong = (tmp / "wrong-ca.crt").read_text()
    for name, image in CLIENTS.values():
        subprocess.run(["docker", "rm", "-f", "-v", name], capture_output=True)
        subprocess.run(["docker", "run", "-d", "--name", name, "--network", network(), "--entrypoint", "sleep",
                        image, "infinity"], check=True, capture_output=True)
        subprocess.run(["docker", "exec", "-u", "root", name, "bash", "-c", "mkdir -p /w && chmod 777 /w"], check=True)
        put(name, CA_NAME, ca)
        put(name, "wrong-ca.crt", wrong)
    S["ca"] = ca


def put(container, name, text):
    subprocess.run(["docker", "exec", "-i", "-u", "root", container, "bash", "-c", f"cat > /w/{name}"], input=text,
                   text=True, check=True)


def sh(container, cmd, stdin=None, user=None, timeout=180):
    args = ["docker", "exec", "-i"] + (["-u", user] if user else []) + [container, "bash", "-c", cmd]
    p = subprocess.run(args, input=stdin, capture_output=True, text=True, timeout=timeout)
    return p.returncode, p.stdout, p.stderr.strip()


def quiet(err):
    return "\n".join(l for l in err.splitlines() if "Using a password on the command line" not in l)


def as_run(line, host=None, user=DBA, pw=DBA_PW):
    """A client line of the guide with its placeholders filled: the host, root -> dba, the password given."""
    out = line.replace("--user=root", f"--user={user}").replace("--password ", f"--password={pw} ")
    return out.replace("audit-db.example.com", host) if host else out


def run_line(fl, line, host):
    """Runs a client line (as_run'd by the caller or not) in flavour `fl`'s client, in /w."""
    rc, out, err = sh(CLIENTS[fl][0], "cd /w && " + as_run(line, host))
    return rc, out, quiet(err)


def client_sql(fl, sql, database=None, user=DBA, pw=DBA_PW, host=None):
    """SQL through flavour `fl`'s client with the guide's own options of that server's client line (its TLS checks):
    the line up to the database name, then `database`."""
    base = S["lines"][fl].split(" audit < ")[0]
    host = host or SERVERS[fl][0]
    rc, out, err = sh(CLIENTS[fl][0], "cd /w && " + as_run(base, host, user, pw) + (f" {database}" if database else ""),
                      stdin=sql)
    return rc, out, quiet(err)


def root_sql(ct, sql, db=None):
    rc, out, err = lib.my_sql(ct, sql, db)
    assert rc == 0, err
    return out


def snapshot(ct, db):
    """What a rerun could change: the tables with their creation time, the columns, the version rows, the row counts."""
    tabs = lib.my_rows(ct, f"SELECT table_name AS t, create_time AS c, table_collation AS co FROM information_schema.tables"
                           f" WHERE table_schema = '{db}' ORDER BY table_name")
    ver = lib.my_rows(ct, f"SELECT version FROM {db}.bc_schema_version") if tabs else []
    rows = {t["t"]: lib.my_one(ct, f"SELECT count(*) AS n FROM {db}.{t['t']}") for t in tabs}
    return {"tables": tabs, "columns": lib.my_columns(ct, db), "version": ver, "rows": rows}


def my_pw(key):
    if key not in S["pw"]:
        S["pw"][key] = "r32g-" + lib.secret_token(12)
        S["secrets"].append((key, S["pw"][key]))
    return S["pw"][key]


# ---------------------------------------------------------------- G
def sec_G():
    sec, first = section()
    bl = blocks(sec, first)
    langs = [(l, n) for l, _, n in bl]
    sql_db = [b for b in bl if b[0] == "sql" and "CREATE DATABASE" in b[1]]
    bash = [b for b in bl if b[0] == "bash"]
    users = [b for b in bl if b[0] == "sql" and "CREATE USER 'bc_writer'" in b[1]]
    owners = [b for b in bl if b[0] == "sql" and "CREATE USER 'bc_owner'" in b[1]]
    answers, owner_answer = guide_answers(sec)
    cmds = bash_commands(bash[0][1]) if bash else []
    lines = {"mysql": [c for l, c in cmds if l == "MySQL" and c.startswith("mysql ")],
             "mariadb": [c for l, c in cmds if l == "MariaDB" and c.startswith("mariadb ")]}
    steps = re.findall(r"^(\d)\. ", sec[sec.find("Instead of running the script"):sec.find("**Create the writer")], re.M)
    check("G1", "USER-GUIDE 'MySQL and MariaDB targets' has the CREATE DATABASE block, the bash block with one sed and "
                "one client line per server, the writer's and the owner's CREATE USER blocks, the owner route's four "
                "steps and the answer table", len(sql_db) == len(bash) == len(users) == len(owners) == 1
          and all(len(v) == 1 for v in lines.values()) and steps == ["1", "2", "3", "4"] and len(answers) >= 10
          and owner_answer, blocks=langs, answers=len(answers), lines=lines, owner_steps=steps, owner_answer=owner_answer)
    S.update(sql_db=sql_db[0], bash=bash[0], users=users[0], owner=owners[0], answers=answers, owner_answer=owner_answer,
             lines={k: v[0] for k, v in lines.items()}, cmds=cmds)
    ip = jenkins_ip()
    S["ip"] = ip
    client_up()
    for fl, (host, ct, _) in SERVERS.items():
        lib.my_ready(ct)
        root_sql(ct, f"DROP USER IF EXISTS '{DBA}'@'%'; CREATE USER '{DBA}'@'%' IDENTIFIED BY '{DBA_PW}';"
                     f" GRANT ALL ON *.* TO '{DBA}'@'%' WITH GRANT OPTION;")
    mdb_client = CLIENTS["mariadb"][0]
    note("G", "arrangement: on each server the administrator account dba@'%' (ALL ON *.* WITH GRANT OPTION), standing "
              "for the guide's root; each server's client in a container on the stack network", jenkins_ip=ip,
         mariadb_image_has_mysql=sh(mdb_client, "command -v mysql || echo none")[1].strip(),
         mysql_client=sh(CLIENTS["mysql"][0], "mysql --version")[1].strip(),
         mariadb_client=sh(mdb_client, "mariadb --version")[1].strip())
    rc, out, err = sh(mdb_client, "mariadb --help --verbose 2>/dev/null | grep -E '^ *--ssl-verify-server-cert|^ssl-verify-server-cert'")
    check("G5", "[guide's MariaDB client line] the MariaDB 11.4 client knows --ssl-verify-server-cert (its --help lists the "
                "option and its default)", rc == 0 and "ssl-verify-server-cert" in out, help=out.strip().splitlines())

    # G2: the guide's claims, before any bc_* table exists
    for fl, (host, ct, _) in SERVERS.items():
        rc, out, err = client_sql(fl, "CREATE DATABASE g_probe; CREATE USER 'g_probe'@'%' IDENTIFIED BY 'g-probe-pw1';"
                                        " SELECT plugin FROM mysql.user WHERE user = 'g_probe';")
        plugin = out.split("\n")[1] if rc == 0 else None
        rc2, _, err2 = client_sql(fl, "GRANT SELECT, INSERT ON g_probe.bc_event TO 'g_probe'@'%';")
        rc3, _, err3 = client_sql(fl, "GRANT SELECT, INSERT ON g_probe.* TO 'g_probe'@'%';")
        client_sql(fl, "DROP USER 'g_probe'@'%'; DROP DATABASE g_probe;")
        want = "caching_sha2_password" if fl == "mysql" else "mysql_native_password"
        check("G2", f"[guide 'a grant on a table needs the table'; '{want}, the default method'] {fl}: CREATE USER ... "
                    f"IDENTIFIED BY gives {want}; GRANT SELECT, INSERT on a table that does not exist is refused, on the "
                    "database it is accepted", plugin == want and rc2 != 0 and "doesn't exist" in err2 and rc3 == 0,
              plugin=plugin, table_grant=(rc2, err2), db_grant=(rc3, err3))

    # G3: CREATE DATABASE as written
    for fl, (host, ct, _) in SERVERS.items():
        rc, out, err = client_sql(fl, S["sql_db"][1])
        check("G3", f"[guide line {S['sql_db'][2]}] {fl}: '{S['sql_db'][1].strip()}' with the server's client: no error, "
                    "the database exists and is empty", rc == 0 and lib.my_tables(ct, "audit") == []
              and lib.my_one(ct, "SELECT count(*) AS n FROM information_schema.schemata WHERE schema_name = 'audit'") == "1",
              rc=rc, err=err)

    # G4: the bash block: unzip on the controller, the guide's sed (GNU sed in the controller, BSD/host sed here)
    cmds = S["cmds"]
    unzip = [c for l, c in cmds if c.startswith("unzip ")]
    seds = {l: c for l, c in cmds if c.startswith("sed ")}
    rc, out, err = sh(lib.CONTAINER, "rm -rf /tmp/r32g && mkdir -p /tmp/r32g && cd /tmp/r32g && " + unzip[0]
                      + " && wc -c < V1__tables.sql")
    shipped = (lib.ROOT / "src/main/resources/io/jenkins/plugins/batchcontrol/ops/sql/mysql/V1__tables.sql").read_text()
    extracted = sh(lib.CONTAINER, "cat /tmp/r32g/V1__tables.sql")[1]
    check("G4", f"[guide line {S['bash'][2]}] the unzip command as written, on the controller ($JENKINS_HOME of the "
                "official image, the plugin as installed): exit 0, V1__tables.sql equals the script of the source tree",
          len(unzip) == 1 and rc == 0 and extracted == shipped and "${collation}" in extracted, command=unzip, rc=rc,
          err=err, bytes=out.strip())
    tmp = lib.OUT / "guide-sql"
    tmp.mkdir(parents=True, exist_ok=True)
    (tmp / "V1__tables.sql").write_text(extracted, encoding="utf-8")
    files = {}
    for fl, (host, ct, coll) in SERVERS.items():
        label = "MySQL" if fl == "mysql" else "MariaDB"
        cmd = seds.get(label, "")
        m = re.search(r"> (\S+)$", cmd)
        name = m.group(1) if m else "?"
        rc, _, err = sh(lib.CONTAINER, f"cd /tmp/r32g && {cmd}")
        gnu = sh(lib.CONTAINER, f"cat /tmp/r32g/{name}")[1]
        p = subprocess.run(["bash", "-c", cmd], cwd=tmp, capture_output=True, text=True)
        bsd = (tmp / name).read_text(encoding="utf-8") if (tmp / name).exists() else None
        check("G4", f"[guide] {label}: '{cmd}' with GNU sed (controller) and with {platform.system()} sed: the same file, "
                    f"no ${{collation}} left, every table COLLATE={coll}, and the client line of {label} reads that file",
              rc == 0 and p.returncode == 0 and gnu == bsd and "${collation}" not in gnu
              and gnu.count(f"COLLATE={coll}") == 13 and gnu.count("CREATE TABLE IF NOT EXISTS `") == 13
              and S["lines"][fl].endswith(f"< {name}"), rc=(rc, p.returncode), err=(err, p.stderr), same=gnu == bsd,
              file=name)
        files[fl] = (name, gnu)
    for fl in SERVERS:  # both files in both clients (the MariaDB file on MySQL below)
        for name, text in files.values():
            put(CLIENTS[fl][0], name, text)
    S["files"] = files

    # the guide: "The MariaDB file on a MySQL server fails with ERROR 1273 (HY000) ... Unknown collation:
    # 'utf8mb4_nopad_bin', and creates nothing."
    client_sql("mysql", "CREATE DATABASE g_paste;")
    line = as_run(S["lines"]["mysql"], "export-mysql").replace(" audit < " + files["mysql"][0],
                                                              " g_paste < " + files["mariadb"][0])
    rc, _, err = run_line("mysql", line, "export-mysql")
    tabs = lib.my_tables(lib.MY, "g_paste")
    client_sql("mysql", "DROP DATABASE g_paste;")
    check("G4", "[guide 'The MariaDB file on a MySQL server fails with ERROR 1273 (HY000) ... Unknown collation: "
                "'utf8mb4_nopad_bin', and creates nothing'] the MySQL client line with the MariaDB file, into an empty "
                "database", rc != 0 and re.search(r"ERROR 1273 \(HY000\) at line \d+: Unknown collation: 'utf8mb4_nopad_bin'",
                                                  err) and tabs == [], rc=rc, err=err, tables=tabs)

    # G5: the client lines. First what their TLS options refuse (nothing may be created), then as written.
    alias = {"mysql": "export-mysql-alias",  # a network alias of export-mysql that its certificate does not name
             "mariadb": subprocess.run(["docker", "inspect", "-f", "{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}",
                                        lib.MDB], capture_output=True, text=True).stdout.strip()}  # its address: not named
    for fl, (host, ct, coll) in SERVERS.items():
        line = S["lines"][fl]
        rc_w, _, err_w = run_line(fl, line.replace(CA_NAME, "wrong-ca.crt"), host)
        rc_h, _, err_h = run_line(fl, line, alias[fl])
        plain = re.sub(r" --ssl\S+", "", line)
        tabs = lib.my_tables(ct, "audit")
        check("G5", f"[guide 'Both client lines check the server's certificate and host name before the password is "
                    f"sent'] {fl}: the client line as written but with a CA that did not issue the server's certificate "
                    f"fails; with the right CA but the host {alias[fl]} (not in the certificate) fails; neither creates "
                    "a table", rc_w != 0 and rc_h != 0 and tabs == [], wrong_ca=(rc_w, err_w), wrong_host=(rc_h, err_h),
              tables=tabs)
        S.setdefault("plain", {})[fl] = plain
    for fl, (host, ct, coll) in SERVERS.items():
        line = S["lines"][fl]
        rc, out, err = run_line(fl, line, host)
        snap = snapshot(ct, "audit")
        # JSON columns: MariaDB's JSON is LONGTEXT in utf8mb4_bin (its own alias), MySQL's has no collation
        json_coll = sorted({c[3] for cols in snap["columns"].values() for c in cols if c[0] in lib.MY_JSON_COLS})
        bad_coll = {t: [c for c in cols if c[3] not in (None, coll) and c[0] not in lib.MY_JSON_COLS]
                    for t, cols in snap["columns"].items()}
        bad_coll = {t: v for t, v in bad_coll.items() if v}
        check("G5", f"[guide line {S['bash'][2]}] {fl}: '{line}' (host {host}, admin dba, {CA_NAME} = the stack's CA): "
                    f"exit 0, the 13 tables, bc_schema_version 1, every text column {coll} (the JSON columns aside)",
              rc == 0 and sorted(t["t"] for t in snap["tables"]) == sorted(lib.TABLES)
              and snap["version"] == [{"version": "1"}] and not bad_coll, rc=rc, err=err, tables=len(snap["tables"]),
              version=snap["version"], other_collations=bad_coll, json_collations=json_coll)
        time.sleep(1.1)  # a changed create_time would differ by at least a second
        rc2, _, err2 = run_line(fl, line, host)
        snap2 = snapshot(ct, "audit")
        check("G6", f"[guide 'Run again after it completed, it stops at that last statement with a duplicate-key error, "
                    f"which changes nothing'] {fl}: the second run exits non-zero with ERROR 1062 at the INSERT of the "
                    "version row (the script's last statement), and the tables, their creation times, columns, rows and "
                    "the version are as before",
              rc2 != 0 and re.search(r"ERROR 1062 \(23000\) at line \d+: Duplicate entry '1' for key", err2)
              and snap2 == snap, rc=rc2, err=err2[-300:], same=snap2 == snap)

    # G7: CREATE USER and the 13 GRANTs as written, per flavour
    for fl, (host, ct, _) in SERVERS.items():
        sql = users_sql(S["users"][1], fl, S["ip"], my_pw(f"{fl}_writer"))
        rc, out, err = client_sql(fl, sql)
        u = lib.my_rows(ct, f"SELECT plugin, ssl_type FROM mysql.user WHERE user = 'bc_writer' AND host = '{S['ip']}'")
        grants = lib.my_rows(ct, f"SHOW GRANTS FOR 'bc_writer'@'{S['ip']}'")
        glines = sorted(list(g.values())[0] for g in grants)
        want_plugin = "caching_sha2_password" if fl == "mysql" else "ed25519"
        table_grants = [g for g in glines if " ON `audit`.`bc_" in g]
        expect = {}
        for g in re.findall(r"^GRANT (.+?) ON audit\.(\w+) ", S["users"][1], re.M):
            expect[g[1]] = sorted(x.strip() for x in g[0].split(","))
        got = {}
        for g in table_grants:
            m = re.match(r"GRANT (.+?) ON `audit`\.`(\w+)` TO", g)
            got[m.group(2)] = sorted(x.strip() for x in m.group(1).split(","))
        other = [g for g in glines if g not in table_grants]
        check("G7", f"[guide line {S['users'][2]}] {fl}: the block as written ("
                    + ("CREATE USER ... REQUIRE SSL" if fl == "mysql" else "INSTALL SONAME 'auth_ed25519'; CREATE USER ... "
                       "IDENTIFIED VIA ed25519 USING PASSWORD(...) REQUIRE SSL")
                    + f" and the 13 GRANTs) runs without error; the account uses {want_plugin} with REQUIRE SSL; SHOW "
                      "GRANTS lists exactly the 13 table grants of the block and USAGE",
              rc == 0 and u == [{"plugin": want_plugin, "ssl_type": "ANY"}] and len(expect) == 13 and got == expect
              and len(other) == 1 and other[0].startswith("GRANT USAGE ON *.*"), rc=rc, err=err, account=u,
              grants_missing={k: v for k, v in expect.items() if got.get(k) != v}, other=other, sql_lines=sql.count("\n") + 1)
    # MariaDB: INSTALL SONAME on a stock server (the stack's loads the plugin at start, where INSTALL SONAME is a no-op)
    subprocess.run(["docker", "rm", "-f", "-v", STOCK], capture_output=True)
    subprocess.run(["docker", "run", "-d", "--name", STOCK, "-e", "MARIADB_ROOT_PASSWORD=stock-root-pw",
                    "mariadb:11.4.14"], check=True, capture_output=True)
    try:
        lib.poll(lambda: subprocess.run(["docker", "exec", "-e", "MYSQL_PWD=stock-root-pw", STOCK, "mariadb", "-uroot", "-e",
                                         "SELECT 1"], capture_output=True).returncode == 0, timeout=120, interval=1,
                 what="stock MariaDB up")
        stock = lambda s: subprocess.run(["docker", "exec", "-i", "-e", "MYSQL_PWD=stock-root-pw", STOCK, "mariadb",
                                          "-uroot", "--batch"], input=s, capture_output=True, text=True)
        before = stock("SELECT count(*) FROM information_schema.plugins WHERE plugin_name = 'ed25519' AND plugin_status = 'ACTIVE';").stdout
        mdb_lines = [l for l in users_sql(S["users"][1], "mariadb", "203.0.113.10", "stock-pw-1").splitlines()
                     if l.startswith(("INSTALL", "CREATE USER"))]
        p1 = stock("\n".join(mdb_lines))
        after = stock("SELECT plugin, ssl_type FROM mysql.user WHERE user = 'bc_writer'; SELECT name FROM mysql.plugin;").stdout
        p2 = stock(mdb_lines[0])
        check("G7", "[guide] stock MariaDB 11.4 without ed25519 loaded: INSTALL SONAME 'auth_ed25519' then the ed25519 "
                    "CREATE USER as written: no error, the account uses ed25519 with REQUIRE SSL, the plugin is "
                    "registered (mysql.plugin) so it survives a restart",
              "0" in before.split() and p1.returncode == 0 and "ed25519\tANY" in after and "name\ned25519" in after,
              before=before.split(), rc=p1.returncode, err=p1.stderr.strip(), after=after.split("\n"),
              second_install=(p2.returncode, p2.stderr.strip()))
    finally:
        subprocess.run(["docker", "rm", "-f", "-v", STOCK], capture_output=True)

    # owner route: the database (as the guide's CREATE DATABASE) and the guide's owner block, database audit_owner
    for fl, (host, ct, _) in SERVERS.items():
        sql = users_sql(S["owner"][1], "mysql", S["ip"], my_pw(f"{fl}_owner"), database="audit_owner")  # no variant
        rc, _, err = client_sql(fl, S["sql_db"][1].replace("audit", "audit_owner") + "\n" + sql)
        u = lib.my_rows(ct, f"SELECT plugin, ssl_type FROM mysql.user WHERE user = 'bc_owner' AND host = '{S['ip']}'")
        g = sorted(list(x.values())[0] for x in lib.my_rows(ct, f"SHOW GRANTS FOR 'bc_owner'@'{S['ip']}'"))
        check("G8", f"[guide line {S['owner'][2]}] {fl}: the owner block as written (CREATE USER ... REQUIRE SSL; GRANT "
                    "ALL ON audit.*) runs without error; the owner has all rights on the database",
              rc == 0 and len(u) == 1 and u[0]["ssl_type"] == "ANY"
              and any(x.startswith("GRANT ALL PRIVILEGES ON `audit_owner`.*") for x in g), rc=rc, err=err, account=u,
              grants=g)
    creds = {}
    for fl in SERVERS:
        for who in ("writer", "owner"):
            cid = f"r32g-{fl}-{who}"
            lib.ensure_userpass(cid, f"bc_{who}", my_pw(f"{fl}_{who}"), f"e2e-32 guide {fl} bc_{who}")
            creds[(fl, who)] = cid
    S["creds"] = creds
    sec_browser()


def logger_install():
    out = gv(f"""import java.util.logging.*
def recs = java.util.Collections.synchronizedList([])
def h = new Handler() {{
  void publish(LogRecord r) {{ recs << [r.loggerName, r.level.name,
    (r.message ?: '') + (r.parameters ? ' ' + r.parameters.toList().toString() : '') + (r.thrown ? ' ' + r.thrown : '')] }}
  void flush() {{}}
  void close() {{}}
}}
h.level = Level.ALL
def l = Logger.getLogger('org.mariadb.jdbc'); l.level = Level.ALL; l.addHandler(h)
// the logger itself too: JUL holds loggers weakly, and a collected one forgets its level and handler
System.properties.put('{LOGGER_KEY}', [h, recs, l])
return 'installed'""")
    assert out == "installed", out[:300]
    return out


def logger_read(remove=False):
    return json.loads(gv(f"""import java.util.logging.*
def x = System.properties.get('{LOGGER_KEY}'); if (x == null) return '[]'
def out = groovy.json.JsonOutput.toJson(new ArrayList(x[1]))
if ({str(remove).lower()}) {{ def l = Logger.getLogger('org.mariadb.jdbc'); l.removeHandler(x[0]); l.level = null
  System.properties.remove('{LOGGER_KEY}') }}
return out"""))


def fill(blk, name, host, database, cred):
    """The guide's field values: Name, Host, Database, Credentials; Port and TLS mode left at their defaults."""
    blk.locator("input[name='_.name']").fill(name)
    blk.locator("input[name='_.host']").fill(host)
    blk.locator("input[name='_.database']").fill(database)
    lib.pick(blk, "credentialsId", cred)


def sec_browser():
    ans = S["answers"]
    ready = [a for a in ans if a.startswith("Connected (TLS mode verify-full). Tables: version 1;")]
    none_yet = [a for a in ans if "none yet; this account may create them" in a]
    logger_install()
    s = Session("admin", fresh=True)
    s.go(lib.CONFIG)
    p = s.page
    menu = lib.menu_open(p)
    p.keyboard.press("Escape")
    plan = [("my-guide", "export-mysql", "audit", ("mysql", "writer")),
            ("mdb-guide", "export-mariadb", "audit", ("mariadb", "writer")),
            ("my-owner", "export-mysql", "audit_owner", ("mysql", "owner")),
            ("mdb-owner", "export-mariadb", "audit_owner", ("mariadb", "owner"))]
    got = {}
    for name, host, db, key in plan:
        blk = lib.add_block(p, MY_KIND)
        blk.locator("select[name='_.tlsMode'] option[value='VERIFY_FULL']").wait_for(state="attached", timeout=15000)
        defaults = (blk.locator("input[name='_.port']").input_value(), blk.locator("select[name='_.tlsMode']").input_value())
        fill(blk, name, host, db, S["creds"][key])
        got[name] = (defaults, lib.button_answer(blk, p, "Test connection", r"Connected|Could not connect"))
        lib.shoot(s, blk, f"R32G-{name}-test-connection")
    for name, host, db, key in plan:
        (defaults, a) = got[name]
        if key[1] == "writer":
            want = ready[0] if ready else "<no such row>"
            ok = a == want
        else:
            want = none_yet[0] if none_yet else "<no such row>"
            pat = re.escape(want).replace(re.escape("(...)"), r"\(TLS mode verify-full\)").replace(re.escape("*database*"), db)
            ok = bool(re.fullmatch(pat, a)) and a.endswith(S["owner_answer"].replace(" audit.", f" {db}."))
        check("G8", f"[guide 'Add the target', answer table] {name}: Add target -> {MY_KIND} (menu {menu}), Host {host}, "
                    f"Database {db}, the {key[1]}'s credential; Port 3306 and TLS mode verify-full by default; Test "
                    f"connection says the guide's answer '{want}'", defaults == ("3306", "VERIFY_FULL") and ok,
              defaults=defaults, answer=a)
    since = lib.now_ms()
    lib.save_config(p)
    lib.poll(lambda: all(len(lib.my_tables(ct, "audit_owner")) == 13 for _, ct, _ in SERVERS.values()), timeout=120,
             interval=1, what="13 tables in audit_owner")
    st = {n: lib.caught_up(n, 180) for n, *_ in plan}
    s.go(lib.CONFIG)
    p = s.page
    boxes = {n: lib.status_box(p, n) for n, *_ in plan}
    lib.shoot(s, "#main-panel", "R32G-saved")
    check("G8", "[guide 'when its status shows Delivering'] after Save the four blocks say 'Delivering. ... Nothing "
                "unsent.' (the owner targets made their 13 tables)",
          all(k == "DELIVERING" and t.startswith("Delivering.") and "Nothing unsent." in t for k, t in boxes.values()),
          boxes=boxes, status={n: (v.get("kind"), v.get("caughtUp"), v.get("lastFailure")) for n, v in st.items()})
    for fl, (host, ct, _) in SERVERS.items():
        a, b = lib.my_columns(ct, "audit"), lib.my_columns(ct, "audit_owner")
        check("G8", f"{fl}: the tables the plugin made for the owner (audit_owner) have the same columns, types and "
                    "collations as those of the guide's script (audit)", a == b and len(a) == 13,
              differ={t: (a.get(t), b.get(t)) for t in set(a) | set(b) if a.get(t) != b.get(t)})
    # the owner route: the writer's grants on the tables the owner made, then the credential switched and saved again
    for fl, (host, ct, _) in SERVERS.items():
        sql = "\n".join(l for l in users_sql(S["users"][1], fl, S["ip"], "unused").splitlines() if l.startswith("GRANT"))
        rc, _, err = client_sql(fl, sql.replace(" audit.", " audit_owner."))
        check("G8", f"[guide owner step 2] {fl}: the writer's 13 GRANT lines on audit_owner, now that the plugin has made "
                    "the tables: no error (the writer account exists from G7)", rc == 0, err=err)
    for name, key in (("my-owner", "mysql"), ("mdb-owner", "mariadb")):
        blk = lib.chunk_of(p, name)
        lib.pick(blk, "credentialsId", S["creds"][(key, "writer")])
        a = lib.button_answer(blk, p, "Test connection", r"Connected|Could not connect")
        check("G8", f"[guide owner route] {name}: credential changed to the writer's, Test connection says the ready answer",
              ready and a == ready[0], answer=a)
    since2 = lib.now_ms()
    marks = {fl: lib.my_log_mark(ct) for fl, (_, ct, _) in SERVERS.items()}
    lib.save_config(p)
    st = {n: lib.caught_up(n, 180) for n, *_ in plan}
    s.go(lib.CONFIG)
    p = s.page
    boxes = {n: lib.status_box(p, n) for n, *_ in plan}
    creds_now = {n: lib.chunk_of(p, n).locator("select[name='_.credentialsId']").input_value() for n in ("my-owner", "mdb-owner")}
    lib.shoot(s, "#main-panel", "R32G-owner-switched")
    s.done()
    S["marks"] = marks
    S["since2"] = since2
    check("G8", "[guide owner step 3] after the second save the owner targets use the writer's credential and say "
                "'Delivering. ... Nothing unsent.'; so do the others",
          creds_now == {"my-owner": S["creds"][("mysql", "writer")], "mdb-owner": S["creds"][("mariadb", "writer")]}
          and all(k == "DELIVERING" and "Nothing unsent." in t for k, t in boxes.values()), boxes=boxes, creds=creds_now)
    # owner step 4: the owner's credential out of Jenkins, the account dropped
    for fl in SERVERS:
        lib.remove_credentials(S["creds"][(fl, "owner")])
    left = gv("""import com.cloudbees.plugins.credentials.*
return SystemCredentialsProvider.getInstance().getCredentials().findAll { it.id.endsWith('-owner') && it.id.startsWith('r32g-') }*.id""")
    drops = {fl: client_sql(fl, f"DROP USER 'bc_owner'@'{S['ip']}';")[0] for fl in SERVERS}
    check("G8", "[guide owner step 4] the owner's credentials removed from Jenkins and the owner accounts dropped",
          left == "[]" and drops == {"mysql": 0, "mariadb": 0}, credentials_left=left, drop_rc=drops)

    # G9: one approved run
    lib.delete(PAY)
    assert lib.create(PAY, lib.fs_xml(description="e2e-32 guide run", shell="echo r32g", params=lib.string_p("DATE"))) == 200
    lib.set_property(PAY, approval=True, timer=False, upstream=False)
    st_, rid, _ = lib.run_req("requester", PAY, "r32 guide run", params={"DATE": "2026-12-21"})
    assert rid, ("run request", st_)
    form, dst, _ = lib.L30.browser_decide("approver-1", rid, "approve", "r32 guide go", shot="R32G-approve")
    end = lib.L30.L29.wait_status(rid, ["EXECUTED"], timeout=180)
    builds = lib.L30.runs_of_request(rid).get("builds", [])
    res, _ = lib.wait_build(PAY, 1, timeout=120)
    for n, *_ in plan:
        lib.caught_up(n, 120)
    rows = {}
    for name, host, db, key in plan:
        ct = SERVERS[key[0]][1]
        rows[name] = (lib.my_rows(ct, f"SELECT job_full_name, build_number, result, run_request_id FROM {db}.bc_run"
                                      f" WHERE job_full_name = '{PAY}'"),
                      lib.my_rows(ct, f"SELECT status, decided_by FROM {db}.bc_run_request WHERE id = '{rid}'"))
    want = ([{"job_full_name": PAY, "build_number": "1", "result": "SUCCESS", "run_request_id": rid}],
            [{"status": "EXECUTED", "decided_by": "approver-1"}])
    check("G9", f"requester asks, approver-1 approves in the browser, {PAY}#1 runs: bc_run has its row (SUCCESS, "
                "run_request_id = the request) and bc_run_request says EXECUTED by approver-1, in all four databases "
                "(script route and owner route, MySQL and MariaDB)",
          form and end.get("status") == "EXECUTED" and res == "SUCCESS" and all(v == want for v in rows.values()),
          request=rid, builds=builds, rows=rows)
    counts = {fl: (lib.my_one(ct, "SELECT count(*) AS n FROM audit.bc_event"),
                   lib.my_one(ct, "SELECT count(*) AS n FROM audit_owner.bc_event"),
                   lib.my_one(ct, "SELECT count(*) AS n FROM (SELECT event_id FROM audit.bc_event UNION "
                                  "SELECT event_id FROM audit_owner.bc_event) u")) for fl, (_, ct, _) in SERVERS.items()}
    check("G9", "[guide owner step 3 'The target keeps its position'] the owner-route database holds exactly the events "
                "of the script-route one (same count, same event ids): nothing lost or sent twice across the switch",
          all(a == b == u for a, b, u in counts.values()), counts=counts)
    logins = {fl: lib.my_logins(ct, "bc_writer", S["marks"][fl]) for fl, (_, ct, _) in SERVERS.items()}
    owner_logins = {fl: lib.my_logins(ct, "bc_owner", S["marks"][fl]) for fl, (_, ct, _) in SERVERS.items()}
    check("G9", "from the second save on (credential switched) only bc_writer logs in to either server (the general "
                "logs), every login over TLS", 
          all(v and all("using SSL/TLS" in l for _, l in v) for v in logins.values())
          and not any(owner_logins.values()), writer={k: len(v) for k, v in logins.items()},
          owner={k: len(v) for k, v in owner_logins.items()})

    # G10: logger org.mariadb.jdbc (a handler at ALL; the records at FINE and above are what a FINE recorder gets)
    recs = logger_read(remove=True)
    names = sorted({r[0] for r in recs})
    fine = [r for r in recs if r[1] in ("FINE", "CONFIG", "INFO", "WARNING", "SEVERE")]
    finest = [r for r in recs if r[1] in ("FINER", "FINEST")]
    # the byte columns of the driver's packet dumps ("|000010| 69 61 44 ... | iaDB... |"), joined per record
    def dump(r):
        return "".join(m.replace(" ", "") for m in re.findall(r"^\|[0-9a-f]{6}\| ([0-9A-F ]{49})\|", r[2], re.M)).lower()
    reason = "r32 guide run"
    def has(rs, v):
        return any(v in r[2] or v.encode().hex() in dump(r) for r in rs)
    leaks = [k for k, v in S["secrets"] if has(recs, v)]
    note("G10", "records of logger org.mariadb.jdbc during the run", count=len(recs), fine=len(fine), finest=len(finest),
         levels=sorted({r[1] for r in recs}), loggers=names[:20], fine_sample=[r[2][:160] for r in fine[:6]],
         hidden=sum(r[2].count("com=<hidden>") for r in recs))
    check("G10", "[guide 'add a log recorder for org.mariadb.jdbc at FINE'] the driver's loggers are below "
                 "org.mariadb.jdbc; at FINE there are records (the statements) without packet dumps and without the run "
                 "request's reason", fine and all(n.startswith("org.mariadb.jdbc") for n in names)
          and not any(dump(r) for r in fine) and not has(fine, reason), fine=len(fine))
    check("G10", "[guide 'Do not use FINEST or ALL ... the reason of a run request ends up in the log (the password does "
                 "not)'] at FINEST the packet dumps hold the run request's reason; no record at any level holds a "
                 "database password (as text or as hex)", has(finest, reason) and not leaks, finest=len(finest),
          leaks=leaks)


def cleanup():
    try:
        logger_read(remove=True)
    except Exception:  # noqa: best effort
        pass
    for n in ("my-guide", "mdb-guide", "my-owner", "mdb-owner"):
        try:
            lib.remove_target(n)
        except Exception:  # noqa
            pass
    lib.remove_credentials("r32g-")
    subprocess.run(["docker", "rm", "-f", "-v", STOCK] + [n for n, _ in CLIENTS.values()], capture_output=True)


if __name__ == "__main__":
    lib.run(sys.argv, {"G": sec_G}, cleanup)
