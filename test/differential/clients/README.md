# External task client checks

Runs the official Camunda clients, unmodified, against a running service: fetch and lock (long
polling, several topics, topic options), variables, complete, failure and retries, BPMN error,
lock, extendLock, unlock and Basic auth. Each driver prints PASS or FAIL per check.

Verified with `org.camunda.bpm:camunda-external-task-client` 7.24.0 and
`camunda-external-task-client-js` 3.1.0.

## Run

Start the service on PostgreSQL (the in-memory H2 cannot take `create-admin` from another
process), with port 18090 or set `BASE_URL`:

    export WF_PROFILE=prod WF_DB_URL=jdbc:postgresql://127.0.0.1:5432/wf WF_DB_USER=... \
      WF_DB_PASSWORD=... WF_HTTP_HOST=127.0.0.1 WF_HTTP_PORT=18090
    clojure -M -m wf.main create-admin admin    # password on stdin
    clojure -M -m wf.main serve

Then, with `WF_PASSWORD` set to the admin password, from this directory:

    ./setup.sh
    node driver.mjs <install dir>
    java -cp <classpath> Driver.java

Install the clients outside the repository:

- JavaScript: copy `js/package*.json` into an empty directory and `npm ci --ignore-scripts`.
- Java: the client's runtime dependencies plus `com.sun.xml.bind:jaxb-impl:4.0.5`, which the
  client declares as `provided`. One way, from an empty directory:

      clojure -Srepro -Sdeps '{:mvn/local-repo "repo" :aliases {:c {:replace-paths []
        :replace-deps {org.camunda.bpm/camunda-external-task-client {:mvn/version "7.24.0"}
                       com.sun.xml.bind/jaxb-impl {:mvn/version "4.0.5"}}}}}' -A:c -Spath

## Results

All checks pass, File variables included: set on start and completion, seen in `fetchAndLock`,
and their content loaded by both clients.

Not supported, and not failing a check: `transient` variables (JS `setTransient`) are stored like
any other variable.
