# e2e-24 (D-89 record export, unit r32-export): the e2e image of ../Dockerfile plus the PostgreSQL API plugin and the
# MariaDB API plugin, which carry the JDBC drivers of the database record export targets (PostgreSQL; MySQL / MariaDB,
# #220). Only compose.export.yml builds it, so the stacks of the other units keep the plain image without them (Batch
# Control's dependencies on both are optional).
#
# The first three instructions are those of ../Dockerfile with the same build context (e2e/), so the layers are shared
# with the plain image's build cache; the plugins are added by a second jenkins-plugin-cli call on top. postgresql-api is
# the version the plugin's pom.xml gets from the BOM (Plugin-Dependencies of target/batch-control.hpi). mariadb-api is
# 4.0.0, not the 3.5.10 the BOM manages: a MySQL / MariaDB target refuses a driver below 4.0.0 (design 11a "Driver";
# that refusal is JUnit's T-14-99), so an administrator who uses the kind installs 4.0.0 or later, as here.
ARG JENKINS_TAG=2.568.3-lts-jdk21
FROM jenkins/jenkins:${JENKINS_TAG}

COPY --chown=jenkins:jenkins plugins.txt /usr/share/jenkins/ref/plugins.txt
RUN jenkins-plugin-cli --plugin-file /usr/share/jenkins/ref/plugins.txt

RUN jenkins-plugin-cli --plugins postgresql-api:42.7.11-94.v50c5c1c8f3b_d mariadb-api:4.0.0-212.v0c55d89d2c44

ENV JAVA_OPTS="-Djenkins.install.runSetupWizard=false"
