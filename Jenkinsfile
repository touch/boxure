pipeline {
  agent any

  environment {
    CLOJURE_CLI_HOME = tool name: 'clojure-cli', type: 'com.cloudbees.jenkins.plugins.customtools.CustomTool'
  }

  stages {
    stage('Checkout') {
      steps {
        checkout scm
      }
    }

    stage('Build') {
      steps {
        sh '${CLOJURE_CLI_HOME}/bin/clojure -T:build jar'
      }
    }

    stage('Test') {
      steps {
        sh '${CLOJURE_CLI_HOME}/bin/clojure -T:build test'
      }
    }

    stage('Deploy') {
      steps {
        sh '${CLOJURE_CLI_HOME}/bin/clojure -T:build deploy'
      }
    }
  }
}
