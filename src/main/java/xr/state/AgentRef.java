package xr.state;

import xr.cli.UserError;
import xr.harness.HarnessName;

import java.util.Objects;

/// An agent as `<harness>:<model>` (`claude:opus`, `codex:gpt-6.1-sol`, `omp:openai-codex/gpt-6.1-sol`): who reviewed, or who labelled a finding.
public record AgentRef(HarnessName harness, String model) {
    public AgentRef {
        Objects.requireNonNull(harness, "harness");
        if (model == null || model.isBlank()) throw new IllegalArgumentException("an agent needs a model id");
    }

    /// `<harness>:<model>`, the shape `xr label --source` takes.
    public static AgentRef parse(String value) {
        var colon = value.indexOf(':');
        if (colon <= 0 || colon == value.length() - 1) {
            throw new UserError("an agent reads <harness>:<model> (claude:opus, codex:gpt-6.1-sol); got: " + value);
        }
        return new AgentRef(HarnessName.parse(value.substring(0, colon)), value.substring(colon + 1));
    }

    /// The model without a provider prefix: `openai-codex/gpt-6.1-sol` and `gpt-6.1-sol` are the same model.
    public String baseModel() {
        return model.substring(model.lastIndexOf('/') + 1);
    }

    /// The same model, whichever harness ran it: a label from it on its own findings is self-grading.
    public boolean sameModel(AgentRef other) {
        return baseModel().equals(other.baseModel());
    }

    public String key() {
        return harness.key() + ":" + model;
    }

    @Override
    public String toString() {
        return key();
    }
}
