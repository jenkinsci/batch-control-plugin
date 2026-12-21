#!/bin/sh
# e2e-24 #220 (T-14-128): run by pam_exec for the MariaDB account bc_pam (r32/mariadb-pam). The password the client
# sent arrives on stdin; one line "<UTC time> <user> <password>" goes to /tmp/r32-pam-received in export-mariadb, which
# r32/export.py reads. A client that never sends the password leaves no line.
{ printf '%s %s ' "$(date -u +%Y-%m-%dT%H:%M:%SZ)" "${PAM_USER:-?}"; tr -d '\000'; echo; } >> /tmp/r32-pam-received
exit 0
