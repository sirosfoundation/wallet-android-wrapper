// Follow siros-wallet-core/proving/e2e/tests/v2.rs with the live DC API transcript.
use base64::{engine::general_purpose::URL_SAFE_NO_PAD, Engine as _};
use serde_json::{json, Value};
use siros_mdoc::{Handover, SessionTranscript};
use siros_openid4vp::ids::{ClientId, Nonce, Origin};
use siros_zkp_backend_longfellow::v2::V2;
use siros_zkp_catalogues::{
    artifact::Pinned,
    date::DateTime,
    presenter::Session,
    request_object::jwk_thumbprint,
    testing::v07::vectors,
    verifier_id::{Intermediary, VerifierId},
    verify::{verify, Tolerance, VerifyInput},
};
use std::{
    error::Error,
    path::Path,
    time::{SystemTime, UNIX_EPOCH},
};

fn main() -> Result<(), Box<dyn Error>> {
    let input: Value = serde_json::from_reader(std::io::stdin().lock())?;
    let auth = &input["auth"];
    let metadata = &auth["client_metadata"];
    let query = &input["query"];
    let nym = query["_req"]
        .as_array()
        .ok_or("missing request")?
        .iter()
        .any(|r| r["fn_id"] == "pseudonym");
    let [vector, _, _] = vectors();
    let vector = if nym { vector.v2() } else { vector.age_only() };
    let system = vector.system();
    let pin = &system.circuit_artifact().compressed;
    let path = Path::new(".build/proving/artifacts/longfellow-v2").join(pin.name);
    let backend = V2::load(system, Pinned::check(pin, std::fs::read(path)?)?)?;
    let client = ClientId::parse(auth["client_id"].as_str().ok_or("missing verifier")?)?;
    let session = Session {
        verifier_id: VerifierId::x509_san_dns(&client, Intermediary::Absent)?,
        transcript: SessionTranscript::of(&Handover::DcApi {
            origin: &Origin::parse(input["origin"].as_str().ok_or("missing origin")?)?,
            nonce: &Nonce::parse(auth["nonce"].as_str().ok_or("missing nonce")?)?,
            thumbprint: Some(jwk_thumbprint(&metadata["jwks"]["keys"][0])?),
        })?,
    };
    let now = SystemTime::now().duration_since(UNIX_EPOCH)?.as_secs() as i64;
    let presentation = URL_SAFE_NO_PAD.decode(input["proof"].as_str().ok_or("missing proof")?)?;
    let report = verify(
        &VerifyInput {
            query,
            client_metadata: metadata,
            session: &session,
            presentation: &presentation,
            now: DateTime::from_unix(now).ok_or("invalid time")?,
            tolerance: Tolerance::seconds(5, 120),
            trust_anchors: &[vector.trust_anchor()],
        },
        &backend,
    )?;
    if report.statement().system() != system || report.results().is_empty() == nym {
        return Err("wrong proof result".into());
    }
    println!("{}", json!({"verified":true,"hasPseudonym":nym}));
    Ok(())
}
