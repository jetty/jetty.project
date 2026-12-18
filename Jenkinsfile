#!groovy

pipeline {
  agent none
  // save some io during the build
  options {
    skipDefaultCheckout()
    durabilityHint('PERFORMANCE_OPTIMIZED')
    //buildDiscarder logRotator( numToKeepStr: '60' )
    disableRestartFromStage()
    disableConcurrentBuilds(abortPrevious: true)
  }
  stages {
    stage("Parallel Stage") {
      parallel {
        stage("Build / Test - JDK21 (LTS)") {
          agent { node { label 'linux-dind' } }
          when { beforeAgent true; expression { isReleaseLine() } }
          steps {
            timeout( time: 210, unit: 'MINUTES' ) {
              script{
                properties([buildDiscarder(logRotator(artifactNumToKeepStr: '5', numToKeepStr: env.BRANCH_NAME=='jetty-12.1.x'?'60':'5'))])
              }
              checkout scm
              mavenBuild( "jdk21", "clean install -Ptck -Dspotbugs.skip=true -Djacoco.skip=true", "maven3")
              recordIssues id: "jdk21", name: "Static Analysis jdk21", aggregatingResults: true, enabledForFailure: true,
                            tools: [mavenConsole(), java(), javaDoc()],
                            skipPublishingChecks: true, skipBlames: true
            }
          }
        }

        stage("Build / Test - JDK25 (LTS)") {
          agent { node { label 'linux-dind' } }
          steps {
            timeout( time: 210, unit: 'MINUTES' ) {
              checkout scm
              mavenBuild( "jdk25", "clean install -Ptck -Dspotbugs.skip=true -Djacoco.skip=true", "maven3")
              script {
                // Skip publishing static-analysis warnings on PRs (and other non-release
                // branches); the full matrix on release lines records them instead.
                if (isReleaseLine()) {
                  recordIssues id: "jdk25", name: "Static Analysis jdk25", aggregatingResults: true, enabledForFailure: true, tools: [mavenConsole(), java(), javaDoc()]
                }
              }
            }
          }
        }

        stage("Build / Test - JDK27") {
          agent { node { label 'linux-dind' } }
          when { beforeAgent true; expression { isReleaseLine() } }
          steps {
            timeout( time: 210, unit: 'MINUTES' ) {
              checkout scm
              mavenBuild( "jdk27", "clean install -Ptck -Dspotbugs.skip=true -Djacoco.skip=true", "maven3")
              recordIssues id: "jdk27", name: "Static Analysis jdk27", aggregatingResults: true, enabledForFailure: true, tools: [mavenConsole(), java(), javaDoc()]
            }
          }
        }

        stage("Build / Test - JDK22 Javadoc") {
          agent { node { label 'linux-light' } }
          when { beforeAgent true; expression { isReleaseLine() } }
          steps {
            timeout( time: 180, unit: 'MINUTES' ) {
              checkout scm
              withEnv(["JAVA_HOME=${ tool 'jdk22' }",
                       "PATH+MAVEN=${ tool 'jdk22' }/bin:${tool 'maven3'}/bin",
                       "MAVEN_OPTS=-Xms3G -Xmx5G -Djava.awt.headless=true"]) {
                configFileProvider(
                        [configFile(fileId: 'oss-settings.xml', variable: 'GLOBAL_MVN_SETTINGS'),
                         configFile(fileId: 'maven-build-cache-config.xml', variable: 'MVN_BUILD_CACHE_CONFIG')]) {
                  sh "mvn -e -s $GLOBAL_MVN_SETTINGS -DsettingsPath=$GLOBAL_MVN_SETTINGS clean verify -DskipTests javadoc:jar -B -Peclipse-release -Dgpg.skip=true"
                  sh "mvn -e -s $GLOBAL_MVN_SETTINGS -DsettingsPath=$GLOBAL_MVN_SETTINGS clean install -DskipTests javadoc:aggregate -B -Pjavadoc-aggregate"
                }
              }
            }
          }
        }

        stage("Build / Test - JDK17 (LTS)") {
          agent { node { label 'linux-dind' } }
          when { beforeAgent true; expression { isReleaseLine() } }
          steps {
            timeout( time: 210, unit: 'MINUTES' ) {
              checkout scm
              mavenBuild( "jdk17", "clean install -Ptck -Dspotbugs.skip=true", "maven3") // javadoc:javadoc
              recordIssues id: "analysis-jdk17", name: "Static Analysis jdk17", aggregatingResults: true, enabledForFailure: true,
                            tools: [mavenConsole(), java(), javaDoc()],
                            skipPublishingChecks: true, skipBlames: true
              script {
                if (isMainBranch()) {
                  recordCoverage id: "coverage-jdk17", name: "Coverage jdk17",
                      tools: [[parser: 'JACOCO'], [parser: 'JUNIT', pattern: '**/target/surefire-reports/**/TEST*.xml,**/target/invoker-reports/TEST*.xml']],
                      sourceCodeRetention: 'MODIFIED',
                      sourceDirectories: [[path: 'src/main/java'], [path: 'target/generated-sources/ee8']]
                }
              }
            }
          }
        }

        stage("Reproducible Build") {
          agent { node { label 'linux-light' } }
          steps {
            timeout( time: 180, unit: 'MINUTES' ) {
              checkout scm
              // build twice from scratch and compare, a build cache hit would give back jars from another commit
              mavenBuild( "jdk21", "clean install -Pfast -Dmaven.build.cache.enabled=false -T3", "maven3")
              // compare with what the first build installed, the default "central" id is hidden by the nexus mirror
              // no -T here: compare only works in the last module and expects every other module to be packaged by then
              mavenBuild( "jdk21", "clean verify artifact:compare -Pfast -Dmaven.build.cache.enabled=false -Dreference.repo=file://${env.WORKSPACE}/.repository", "maven3")
            }
          }
        }
      }
    }
  }
  post {
    failure {
      slackNotif()
    }
    unstable {
      slackNotif()
    }
    fixed {
      slackNotif()
      websiteBuild()
    }
    success {
      websiteBuild()
    }
  }
}

def slackNotif() {
  script {
    try {
      if ( env.BRANCH_NAME == 'jetty-10.0.x' || env.BRANCH_NAME == 'jetty-11.0.x' || env.BRANCH_NAME == 'jetty-12.0.x' || env.BRANCH_NAME == 'jetty-12.1.x' ) {
        //BUILD_USER = currentBuild.rawBuild.getCause(Cause.UserIdCause).getUserId()
        // by ${BUILD_USER}
        COLOR_MAP = ['SUCCESS': 'good', 'FAILURE': 'danger', 'UNSTABLE': 'danger', 'ABORTED': 'danger']
        slackSend channel: '#jenkins',
                  color: COLOR_MAP[currentBuild.currentResult],
                  message: "*${currentBuild.currentResult}:* Job ${env.JOB_NAME} build ${env.BUILD_NUMBER} - ${env.BUILD_URL}"
      }
    } catch (Exception e) {
      e.printStackTrace()
      echo "skip failure slack notification: " + e.getMessage()
    }
  }
}

/**
 * To other developers, if you are using this method above, please use the following syntax.
 *
 * mavenBuild("<jdk>", "<profiles> <goals> <plugins> <properties>"
 *
 * @param jdk the jdk tool name (in jenkins) to use for this build
 * @param cmdline the command line in "<profiles> <goals> <properties>"`format.
 * @return the Jenkinsfile step representing a maven build
 */
def mavenBuild(jdk, cmdline, mvnName) {
  script {
    try {
      withEnv(["JAVA_HOME=${ tool "$jdk" }",
               "PATH+MAVEN=${ tool "$jdk" }/bin:${tool "$mvnName"}/bin",
               "MAVEN_OPTS=-Xms3G -Xmx5G -Djava.awt.headless=true"]) {
      configFileProvider(
        [configFile(fileId: 'oss-settings.xml', variable: 'GLOBAL_MVN_SETTINGS')]) {
          def buildCache = useBuildCache()
          if (buildCache) {
            echo "Using build cache"
            extraArgs = " -Dmaven.build.cache.restoreGeneratedSources=false -Dmaven.build.cache.remote.url=http://nexus-service.nexus.svc.cluster.local:8081/repository/maven-build-cache -Dmaven.build.cache.remote.enabled=true -Dmaven.build.cache.remote.save.enabled=true -Dmaven.build.cache.remote.server.id=nexus-cred -Dmaven.repository.credentialScope=id"
          } else {
            // when not using cache
            echo "Not using build cache"
            extraArgs = " -Dmaven.test.failure.ignore=true -Dmaven.build.cache.skipCache=true -Dmaven.build.cache.remote.url=http://nexus-service.nexus.svc.cluster.local:8081/repository/maven-build-cache -Dmaven.build.cache.remote.enabled=true -Dmaven.build.cache.remote.save.enabled=true -Dmaven.build.cache.remote.server.id=nexus-cred -Dmaven.repository.credentialScope=id"
          }
          if (env.BRANCH_NAME ==~ /PR-\d+/) {
            if (pullRequest.labels.contains("build-all-tests")) {
              extraArgs = " -Dmaven.test.failure.ignore=true "
            }
          }
          def dashProfile = ""
          if(useEclipseDash()) {
            dashProfile = " -Peclipse-dash "
          }
          // Pull the gcloud emulator image through the local Nexus proxy instead of gcr.io. A
          // registry mirror cannot do this: dockerd only consults a mirror for Docker Hub.
          def gcloudImage = " -Dgcloud.docker.image.name=nexus-ci-read.nexus.svc.cluster.local:8082/google.com/cloudsdktool/cloud-sdk "
          // fork PRs run this Jenkinsfile from the base branch, so the file may already be gone
          sh "mvn $extraArgs $dashProfile $gcloudImage -s $GLOBAL_MVN_SETTINGS -Dsettings.path=$GLOBAL_MVN_SETTINGS -DsettingsPath=$GLOBAL_MVN_SETTINGS -Dmaven.repo.uri=http://nexus-ci-read.nexus.svc.cluster.local:8081/repository/maven-public/ -ntp -Dmaven.repo.local=.repository -Pci -V -B -e -U $cmdline"
          // the reproducible build stage would overwrite the jdk25 jetty-home archive
          if(saveHome() && env.STAGE_NAME != "Reproducible Build") {
            archiveArtifacts artifacts: ".repository/org/eclipse/jetty/jetty-home/**/jetty-home-*", allowEmptyArchive: true, onlyIfSuccessful: false
          }
        }
      }
    }
    finally
    {
      junit testResults: '**/target/surefire-reports/TEST**.xml,**/target/invoker-reports/TEST*.xml', allowEmptyResults: true
      // thread dumps written by Surefire when a forked JVM had to be killed on timeout
      archiveArtifacts artifacts: '**/target/jstacks/*.txt', allowEmptyArchive: true, onlyIfSuccessful: false, fingerprint: false
    }
  }
}

/**
 * calculate to use cache or not. per default will not run
 */
def useBuildCache() {
  def labelNoBuildCache = false
  if (env.BRANCH_NAME ==~ /PR-\d+/) {
    labelNoBuildCache = pullRequest.labels.contains("build-no-cache")
  }
  def noBuildCache = (env.BRANCH_NAME == 'jetty-12.1.x') || labelNoBuildCache;
  return !noBuildCache;
  // want to skip build cache
  // return false
}

def useEclipseDash() {
  if (env.BRANCH_NAME ==~ /PR-\d+/) {
    return pullRequest.labels.contains("eclipse-dash")
  }
  return false
}

def saveHome() {
  if (env.BRANCH_NAME ==~ /PR-\d+/) {
    return pullRequest.labels.contains("save-home")
  }
  return false;
}

def isMainBranch() {
  return (env.BRANCH_NAME == 'jetty-10.0.x' || env.BRANCH_NAME == 'jetty-11.0.x' || env.BRANCH_NAME == 'jetty-12.0.x' || env.BRANCH_NAME == 'jetty-12.1.x')
}

/**
 * The release lines that build the full JDK matrix. Every other build (PRs and all
 * other branches) runs only the latest-LTS stage (JDK25), which has no `when` guard.
 */
def isReleaseLine() {
  return (env.BRANCH_NAME == 'jetty-12.0.x' ||
          env.BRANCH_NAME == 'jetty-12.1.x' ||
          env.BRANCH_NAME == 'jetty-13.0.x')
}

def websiteBuild() {
  script {
    try {
      if (isMainBranch()) {
        build(job: 'website/jetty.website/main', propagate: false, wait: false)
      }
    } catch (Exception e) {
      e.printStackTrace()
      echo "skip website build triggering: " + e.getMessage()
    }
  }
}

// vim: et:ts=2:sw=2:ft=groovy
