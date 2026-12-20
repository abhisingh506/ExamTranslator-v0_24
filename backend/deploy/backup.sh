#!/bin/bash
# Daily SQLite backup (safe while the server is running). Keeps 14 days.
# cron:  15 2 * * *  /opt/exam-api/deploy/backup.sh
set -e
DIR=/var/backups/exam-api
mkdir -p "$DIR"
sqlite3 /opt/exam-api/data/exam_translator.db ".backup '$DIR/exam_$(date +%F).db'"
find "$DIR" -name 'exam_*.db' -mtime +14 -delete
