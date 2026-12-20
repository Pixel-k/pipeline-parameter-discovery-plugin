package io.jenkins.plugins.parameterdiscovery;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import org.junit.jupiter.api.Test;

class ParameterReaderTest {
    @Test
    void extractsOnlyRealDirectParametersInOrder() {
        var result = ParameterReader.read("""
            // parameters { string(name:'NOT_REAL') }
            pipeline {
                agent none
                parameters {
                    string(name: 'TARGET', defaultValue: 'staging', description: 'Where?', trim:true)
                    booleanParam(defaultValue: true, name: "VERIFY")
                    choice(name:'COLOR', choices:['blue','green'])
                    text(name:'NOTES')
                }
                stages { stage('ship') { steps { echo 'parameters { }' } } }
            }
            """);
        assertEquals(
                List.of(
                        new ParameterReader.Spec("string", "TARGET", "Where?", "staging", true, List.of()),
                        new ParameterReader.Spec("booleanParam", "VERIFY", "", "true", false, List.of()),
                        new ParameterReader.Spec("choice", "COLOR", "", "blue", false, List.of("blue", "green")),
                        new ParameterReader.Spec("text", "NOTES", "", "", false, List.of())),
                result);
    }

    @Test
    void rejectsDynamicOrAmbiguousFormsAsAWhole() {
        for (String input : List.of(
                "string(name:'X',defaultValue:env.BRANCH_NAME)",
                "string(name:'X',defaultValue:\"${env.BRANCH_NAME}\")",
                "string(name:'X',defaultValue:getDefault())",
                "string(name:'X', trim:'false')",
                "string(name:'X', mystery:true)",
                "booleanParam(name:'X',defaultValue:'false')",
                "choice(name:'X',choices:[])",
                "choice(name:'X',choices:['yes',env.OTHER])",
                "password(name:'X')",
                "string(name:'ok')",
                "string(name:'bad name')",
                "string(name:'X'); println 'no'",
                "this.string(name:'X')")) {
            String script = "pipeline { parameters { string(name:'OK'); " + input + " }; stages{} }";
            assertThrows(IllegalArgumentException.class, () -> ParameterReader.read(script), input);
        }
    }

    @Test
    void rejectsOtherStructuresAndLimitsInput() {
        for (String input : List.of(
                "pipeline {",
                "node { parameters { string(name:'BAD') } }",
                "pipeline { parameters{}; parameters{}; stages{} }",
                "pipeline { parameters { string(name:'x') }; stages{} }; pipeline { stages{} }",
                "pipeline { parameters { string(name:'x') }; stages{} }" + " ".repeat(270000))) {
            assertThrows(IllegalArgumentException.class, () -> ParameterReader.read(input));
        }
    }

    @Test
    void readsWithoutExecutingStepsOrTransformations() {
        var source = "pipeline { agent none; stages { stage('x') { steps { error('do not run') } } } }";
        assertEquals(List.of(), ParameterReader.read(source));
    }

    @Test
    void neverRunsTopLevelCodeOrExposesSourceInErrors() {
        String key = "parameter.discovery.script.executed";
        assertNull(System.getProperty(key));
        var problem = assertThrows(
                IllegalArgumentException.class,
                () -> ParameterReader.read("System.setProperty('" + key
                        + "','should-not-be-visible'); pipeline { agent none; stages{} }"));
        assertNull(System.getProperty(key));
        assertFalse(problem.getMessage().contains("should-not-be-visible"));
        assertNull(problem.getCause());
    }

    @Test
    void supportsLiteralEscapesAndIgnoresDecoysInsideStrings() {
        var form = ParameterReader.read("""
            pipeline {
               agent any
               parameters {
                   string(name:'X', defaultValue:'}{ // parameters {')
                   choice(name:'MODE', choices:['dev', 'stage', 'prod'])
                   booleanParam(name:'DO_TEST')
               }
               stages { stage('Read') { steps { echo "}" } } }
            }
            """);
        assertEquals("}{ // parameters {", form.get(0).value());
        assertEquals(List.of("dev", "stage", "prod"), form.get(1).choices());
        assertEquals("false", form.get(2).value());
    }

    @Test
    void rejectsExcessiveOrMalformedInput() {
        var declarations = new StringBuilder();
        for (int i = 0; i < 101; i++)
            declarations.append("string(name:'N").append(i).append("');");
        for (String bad : List.of(
                declarations.toString(),
                "string(name:'X', defaultValue:'" + "x".repeat(8193) + "')",
                "choice(name:'X', choices:[" + "'x',".repeat(257) + "])",
                "string(name:'X',name:'Y')",
                "string(name:'X',defaultValue:null)",
                "string(name:'X',defaultValue:'a'+'b')",
                "string(name:'X',defaultValue:3)",
                "if(true) {string(name:'X')}",
                "string(name:'X') { echo 'ok' }",
                "string(name:'X',description:'\\u0001')")) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> ParameterReader.read("pipeline { agent none; parameters {" + bad + "}; stages{} }"),
                    () -> bad.substring(0, Math.min(bad.length(), 32)));
        }
    }
}
