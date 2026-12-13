/*
 * Copyright 2026 DVARA Labs, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.dvarahq.gateway.core.enforcement;

import com.dvarahq.core.enforcement.ContinuationGroup;
import com.dvarahq.core.enforcement.ControlFinding;
import com.dvarahq.core.enforcement.Detection;
import com.dvarahq.core.enforcement.Disposition;
import com.dvarahq.core.enforcement.EditApplication;
import com.dvarahq.core.enforcement.EnforcementResult;
import com.dvarahq.core.enforcement.ResponseDocument;
import com.dvarahq.core.enforcement.StreamingEnforcementEngine;
import com.dvarahq.core.enforcement.StreamingPosture;
import com.dvarahq.core.enforcement.TextEdit;
import com.dvarahq.core.enforcement.TextSpan;

import com.dvarahq.core.exception.GatewayException;
import com.dvarahq.core.pii.PiiEdit;
import com.dvarahq.core.pii.PiiEnforcer;

import java.util.ArrayList;
import java.util.List;

/**
 * Runs a deprecated {@link PiiEnforcer} behind the engine contract (decision 3).
 *
 * <p>{@code PiiEnforcer} stays for the rest of the 1.x line rather than being broken in a minor
 * release, so a caller that has one — every A2A call site until the service is rewired, and any
 * embedder — reaches the new guards through this.</p>
 *
 * <p><b>It returns no audit intents, and that is not an omission.</b> The legacy enforcer writes its
 * own audit events inside {@code enforceResponseEdits}; returning intents as well would record every
 * occurrence twice. The duplicate-audit problem the engine exists to fix is a property of that older
 * contract, and an adapter cannot fix it — it can only avoid making it worse.</p>
 *
 * <p>Each group is enforced separately, which is one call per group rather than one per response.
 * Also a property of the older contract: it takes a string, so there is nothing else to hand it. A
 * native engine does better.</p>
 */
public final class PiiEnforcerEngineAdapter implements StreamingEnforcementEngine {

    private final PiiEnforcer enforcer;

    public PiiEnforcerEngineAdapter(PiiEnforcer enforcer) {
        this.enforcer = enforcer;
    }

    @Override
    public EnforcementResult enforce(ResponseDocument document, StreamingPosture posture,
                                     String workspaceId) {
        List<TextEdit> edits = new ArrayList<>();
        List<Detection> detections = new ArrayList<>();
        for (ContinuationGroup group : document.groups()) {
            String text = group.text();
            if (text.isEmpty()) {
                continue;
            }
            List<PiiEdit> found;
            try {
                found = enforcer.enforceResponseEdits(text, workspaceId);
            } catch (GatewayException e) {
                if (!"PII_DETECTED".equals(e.getCode())) {
                    throw e;
                }
                return new EnforcementResult(document, List.of(),
                        List.of(new ControlFinding(ControlFinding.Control.PII,
                                posture.piiAction().name(), ControlFinding.Outcome.REFUSED, List.of())),
                        Disposition.REFUSED, List.of());
            }
            for (PiiEdit edit : found) {
                TextSpan span = new TextSpan(group.positionAt(edit.start()), group.positionAt(edit.end()));
                edits.add(new TextEdit(span, edit.replacement()));
                detections.add(new Detection("PII", "pii", span, 1.0));
            }
        }
        if (edits.isEmpty()) {
            return EnforcementResult.allowed(document);
        }
        return new EnforcementResult(EditApplication.apply(document, edits), edits,
                List.of(new ControlFinding(ControlFinding.Control.PII, posture.piiAction().name(),
                        ControlFinding.Outcome.TRANSFORMED, detections)),
                Disposition.TRANSFORMED, List.of());
    }
}
