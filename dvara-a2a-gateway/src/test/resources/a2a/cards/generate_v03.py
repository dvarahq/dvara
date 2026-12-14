# Copyright 2026 DVARA Labs, Inc.
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
# Writes v03-sdk-served.json and v03-sdk-key.jwk.json, kept here as v03-sdk-signed.json and .key.json. Run with a2a-sdk[signing] 0.3.26: python generate_v03.py <out-dir>
"""Sign a v0.3 Agent Card with a2a-python 0.3 and write it the way that SDK serves it."""
import json, sys
from cryptography.hazmat.primitives.asymmetric import ed25519
from jwt import PyJWK
from jwt.algorithms import OKPAlgorithm
import a2a.types as t
from a2a.utils.signing import create_agent_card_signer

out = sys.argv[1]
priv = ed25519.Ed25519PrivateKey.generate()
pub_jwk = json.loads(OKPAlgorithm.to_jwk(priv.public_key()))
pub_jwk["kid"] = "planner-2026"
priv_jwk = json.loads(OKPAlgorithm.to_jwk(priv))
priv_jwk["kid"] = "planner-2026"

card = t.AgentCard(
    name="Planner",
    description="Plans trips.",
    version="1.4.0",
    url="https://planner.example.com/a2a",
    capabilities=t.AgentCapabilities(streaming=True),
    default_input_modes=["text/plain"],
    default_output_modes=["text/plain"],
    skills=[t.AgentSkill(id="plan", name="Plan", description="Plan a trip.", tags=["travel"])],
    security_schemes={"key": t.SecurityScheme(root=t.APIKeySecurityScheme(in_="header", name="X-API-Key"))},
    security=[{"key": []}],
)
signer = create_agent_card_signer(PyJWK(priv_jwk), {"alg": "EdDSA", "typ": "JOSE", "kid": "planner-2026"})
signed = signer(card)
served = signed.model_dump(mode="json", exclude_none=True)   # what an a2a-python 0.3 server returns
with open(out + "/v03-sdk-served.json", "w") as f:
    json.dump(served, f, indent=2)
with open(out + "/v03-sdk-key.jwk.json", "w") as f:
    json.dump(pub_jwk, f)
print(json.dumps(served, indent=1))
