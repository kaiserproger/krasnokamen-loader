package dev.krasnokamen.agent.javaagent;

record ScenarioUseResult(String result, ClientStateEvents.PredictionSubmission prediction) {
    ScenarioUseResult(String result) {
        this(result, null);
    }
}
