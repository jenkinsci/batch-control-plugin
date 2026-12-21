# e2e-24 (D-89 record export, unit r32-export): the e2e image of ../Dockerfile plus the PostgreSQL API plugin, which
# carries the JDBC driver a database record export target uses. Only compose.export.yml builds it, so the stacks of the
# other units keep the plain image without the plugin (Batch Control's dependency on it is optional).
#
# The first three instructions are those of ../Dockerfile with the same build context (e2e/), so the layers are shared
# with the plain image's build cache; the plugin is added by a second jenkins-plugin-cli call on top. The version is the
# one the plugin's pom.xml gets from the BOM (Plugin-Dependencies of target/batch-control.hpi).
ARG JENKINS_TAG=2.568.3-lts-jdk21
FROM jenkins/jenkins:${JENKINS_TAG}

COPY --chown=jenkins:jenkins plugins.txt /usr/share/jenkins/ref/plugins.txt
RUN jenkins-plugin-cli --plugin-file /usr/share/jenkins/ref/plugins.txt

RUN jenkins-plugin-cli --plugins postgresql-api:42.7.11-94.v50c5c1c8f3b_d

ENV JAVA_OPTS="-Djenkins.install.runSetupWizard=false"
