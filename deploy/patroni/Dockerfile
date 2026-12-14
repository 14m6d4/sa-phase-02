# PostgreSQL 18 under Patroni, for the high-availability overlay (docker-compose.ha.yml) only.
FROM postgres:18
# apt over HTTPS (some networks refuse plain HTTP); the image has no CA bundle until ca-certificates is installed
COPY --from=redis:7-alpine /etc/ssl/certs/ca-certificates.crt /etc/ssl/certs/ca-certificates.crt
RUN sed -i 's|http://|https://|' /etc/apt/sources.list.d/* \
	&& apt-get update \
	&& apt-get install -y --no-install-recommends ca-certificates python3-venv \
	&& rm -rf /var/lib/apt/lists/* \
	&& python3 -m venv /opt/patroni \
	&& /opt/patroni/bin/pip install --no-cache-dir 'patroni[etcd3,psycopg3]==4.1.5'
COPY patroni.yml /etc/patroni/patroni.yml
COPY --chmod=755 post_bootstrap.sh /etc/patroni/post_bootstrap.sh
USER postgres
ENTRYPOINT ["/opt/patroni/bin/patroni"]
CMD ["/etc/patroni/patroni.yml"]
