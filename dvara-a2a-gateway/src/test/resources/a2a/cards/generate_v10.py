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
# Writes v10-sdk-served.json and v10-sdk-key.jwk.json, kept here as v10-dual-sdk-signed.json and .key.json (and, with the 0.3 interface entry removed, as v10-sdk-signed.json and .key.json).
# Run with a2a-sdk[signing] 1.2.2: python generate_v10.py <out-dir>
"""Sign a v1.0 Agent Card with a2a-python 1.x and write it the way that SDK serves it."""
import json, sys
from cryptography.hazmat.primitives.asymmetric import ec
from jwt import PyJWK
from jwt.algorithms import ECAlgorithm
from google.protobuf.json_format import MessageToDict
import a2a.types as t
from a2a.utils.signing import create_agent_card_signer
from a2a.server.request_handlers.response_helpers import agent_card_to_dict

out = sys.argv[1]
priv = ec.generate_private_key(ec.SECP256R1())
pub_jwk = json.loads(ECAlgorithm.to_jwk(priv.public_key()))
pub_jwk["kid"] = "researcher-2026"
priv_jwk = json.loads(ECAlgorithm.to_jwk(priv))
priv_jwk["kid"] = "researcher-2026"

card = t.AgentCard(
    name="Researcher",
    description="Finds and summarises papers.",
    version="2.1.0",
    supported_interfaces=[t.AgentInterface(url="https://researcher.example.com/a2a",
                                           protocol_binding="JSONRPC", protocol_version="1.0"),
                          t.AgentInterface(url="https://researcher.example.com/a2a/v03",
                                           protocol_binding="JSONRPC", protocol_version="0.3")],
    provider=t.AgentProvider(organization="Example Labs", url="https://example.com"),
    capabilities=t.AgentCapabilities(streaming=True, push_notifications=False),
    default_input_modes=["text/plain"],
    default_output_modes=["text/plain", "application/json"],
    skills=[t.AgentSkill(id="summarize", name="Summarize", description="Summarise a paper.",
                         tags=["papers"], examples=["Summarise arXiv 2401.00001"])],
    security_schemes={"bearer": t.SecurityScheme(
        http_auth_security_scheme=t.HTTPAuthSecurityScheme(scheme="Bearer", bearer_format="JWT"))},
    security_requirements=[t.SecurityRequirement(schemes={"bearer": t.StringList(list=[])})],
)
signer = create_agent_card_signer(PyJWK(priv_jwk), {"alg": "ES256", "typ": "JOSE", "kid": "researcher-2026"})
signed = signer(card)
served = agent_card_to_dict(signed)      # what an a2a-python 1.x server returns at /.well-known/agent-card.json
plain = MessageToDict(signed)            # the 1.0 card alone
with open(out + "/v10-sdk-served.json", "w") as f:
    json.dump(served, f, indent=2)
with open(out + "/v10-sdk-plain.json", "w") as f:
    json.dump(plain, f, indent=2)
with open(out + "/v10-sdk-key.jwk.json", "w") as f:
    json.dump(pub_jwk, f)
print(json.dumps(served, indent=1)[:3000])
