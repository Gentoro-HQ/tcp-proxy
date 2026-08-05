# tcp-proxy — developer tasks.
# Run `make` or `make help` to list targets.

# --- Toolchain (Java 26) ---------------------------------------------------------
JAVA_HOME ?= /opt/homebrew/opt/openjdk@26/libexec/openjdk.jdk/Contents/Home
PATH := $(JAVA_HOME)/bin:$(PATH)
export JAVA_HOME
export PATH

MVN     ?= mvn
JAVA    := $(JAVA_HOME)/bin/java
VERSION ?= 1.0.0-SNAPSHOT

SERVER_JAR    := tcp-proxy-server/target/tcp-proxy-server-$(VERSION).jar
CLIENT_JAR    := tcp-proxy-client/target/tcp-proxy-client-$(VERSION).jar
SERVER_CONFIG ?= config/server.yaml
CLIENT_CONFIG ?= config/client.yaml
ACTUATOR_PORT ?= 9000

.DEFAULT_GOAL := help

# --- Help ------------------------------------------------------------------------
.PHONY: help
help: ## Show this help
	@echo "tcp-proxy — available targets:"
	@grep -hE '^[a-zA-Z0-9_-]+:.*?## ' $(MAKEFILE_LIST) \
		| sort \
		| awk 'BEGIN {FS = ":.*?## "}; {printf "  \033[36m%-18s\033[0m %s\n", $$1, $$2}'

# --- Build & test ----------------------------------------------------------------
.PHONY: build
build: ## Clean compile + unit tests + package (produces runnable jars)
	$(MVN) clean package

.PHONY: compile
compile: ## Compile all modules (no tests)
	$(MVN) -q clean compile

.PHONY: test
test: ## Run unit tests only (surefire)
	$(MVN) test

.PHONY: verify
verify: ## Run everything: unit + integration tests (failsafe)
	$(MVN) clean verify

.PHONY: it
it: ## Alias for `verify` (runs the end-to-end integration tests)
	$(MVN) verify

.PHONY: install
install: ## Install all modules to the local Maven repository
	$(MVN) clean install

.PHONY: test-release
test-release: ## Test the release scripts against a mock GitHub API (no network)
	./scripts/test/release-scripts-test.sh

.PHONY: package
package: ## Build jars quickly, skipping tests
	$(MVN) -DskipTests package

# --- Certificates ----------------------------------------------------------------
.PHONY: certs
certs: ## Generate a development PKI into config/pki (CA + server + client)
	./scripts/gen-dev-certs.sh

# --- Run -------------------------------------------------------------------------
$(SERVER_JAR):
	$(MVN) -q -DskipTests -pl tcp-proxy-server -am package

$(CLIENT_JAR):
	$(MVN) -q -DskipTests -pl tcp-proxy-client -am package

.PHONY: run-server
run-server: $(SERVER_JAR) ## Run the server with $(SERVER_CONFIG) (needs `make certs` first)
	$(JAVA) -jar $(SERVER_JAR) $(SERVER_CONFIG)

.PHONY: run-client
run-client: $(CLIENT_JAR) ## Run the client with $(CLIENT_CONFIG) (needs `make certs` first)
	$(JAVA) -jar $(CLIENT_JAR) $(CLIENT_CONFIG)

# --- Observability (server must be running) --------------------------------------
.PHONY: sessions
sessions: ## Show active sessions from the actuator endpoint
	@curl -s http://127.0.0.1:$(ACTUATOR_PORT)/actuator/sessions || echo "(is the server running?)"

.PHONY: health
health: ## Show actuator health
	@curl -s http://127.0.0.1:$(ACTUATOR_PORT)/actuator/health || echo "(is the server running?)"

.PHONY: metrics
metrics: ## Scrape Prometheus metrics from the actuator endpoint
	@curl -s http://127.0.0.1:$(ACTUATOR_PORT)/actuator/metrics || echo "(is the server running?)"

# --- Dependencies / hygiene ------------------------------------------------------
.PHONY: deps
deps: ## Print the resolved dependency tree
	$(MVN) dependency:tree

.PHONY: enforce
enforce: ## Verify dependency convergence / hygiene rules (maven-enforcer)
	$(MVN) -q validate

# --- Housekeeping ----------------------------------------------------------------
.PHONY: clean
clean: ## Remove Maven build output (target/)
	$(MVN) clean

.PHONY: clean-all
clean-all: clean ## Also remove runtime data, logs, generated PKI, and client state
	rm -rf data logs config/pki .tcp-proxy

.PHONY: version
version: ## Print toolchain versions
	@$(JAVA) -version
	@echo "---"
	@$(MVN) -v
