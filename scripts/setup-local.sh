#!/bin/sh
set -eu
cd "$(dirname "$0")/.."

if [ -e .env ]; then
    printf '%s\n' '.env already exists. Review it before starting Docker Compose.'
    exit 0
fi

password=$(openssl rand -hex 32)
umask 077
set -C
sed "s/^BANK_DB_PASSWORD=$/BANK_DB_PASSWORD=$password/" .env.example > .env
printf '%s\n' 'Created .env with a random database password.'
