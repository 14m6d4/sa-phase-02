# Sourced by the scripts that run psql in the stack. pg_primary prints the compose service of the PostgreSQL
# primary: postgres in the default topology; under docker-compose.ha.yml whichever Patroni node (postgres, pg2,
# pg3) leads now. Fails while no node is primary (in the middle of a failover). Leaves stdin alone, so a heredoc
# still reaches the psql it is resolved for.
pg_primary() {
	local service
	for service in $(docker compose config --services | grep -xE 'postgres|pg[0-9]+'); do
		[ "$(docker compose exec -T "$service" psql -U postgres -d ticket -tAc 'SELECT pg_is_in_recovery()' </dev/null 2>/dev/null)" = f ] \
			&& { echo "$service"; return 0; }
	done
	return 1
}
