use crate::config_wire::{self, Fields, Value};
use config_core::{document::Document, schema, store};
use jni::JNIEnv;
use jni::objects::{JByteArray, JClass};
use jni::sys::jbyteArray;
use std::panic::{AssertUnwindSafe, catch_unwind};
use std::path::Path;
use std::ptr;

enum Failure {
    Bridge(&'static str),
    Store(store::Error),
}

impl From<&'static str> for Failure {
    fn from(message: &'static str) -> Self {
        Self::Bridge(message)
    }
}

impl From<store::Error> for Failure {
    fn from(error: store::Error) -> Self {
        Self::Store(error)
    }
}

#[unsafe(no_mangle)]
pub extern "system" fn Java_dev_milesarch_rustermux_shared_termux_settings_config_NativeConfig_invoke(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    request: JByteArray<'_>,
) -> jbyteArray {
    // JNI owns the caller's array. Only owned bytes enter the Rust core. No references escape.
    let result = catch_unwind(AssertUnwindSafe(|| {
        let bytes = if request.is_null() {
            config_wire::encode(1, message("Missing configuration bridge request"))
        } else if env.get_array_length(&request)? as usize > config_wire::MAX_FRAME {
            config_wire::encode(
                1,
                message("Configuration bridge request exceeds its size limit"),
            )
        } else {
            let request = env.convert_byte_array(&request)?;
            invoke(&request)
        };
        let bytes = bytes.expect("short bridge failure response must fit");
        env.byte_array_from_slice(&bytes).map(JByteArray::into_raw)
    }));
    match result {
        Ok(Ok(array)) => array,
        Ok(Err(_)) | Err(_) => {
            if !env.exception_check().unwrap_or(true) {
                let _ = env.throw_new("java/io/IOException", "Native configuration bridge failed");
            }
            ptr::null_mut()
        }
    }
}

fn message(text: impl Into<String>) -> Fields {
    Fields::from([("message".into(), Value::String(text.into()))])
}

fn invoke(request: &[u8]) -> config_wire::WireResult<Vec<u8>> {
    let outcome = config_wire::decode(request)
        .map_err(Failure::from)
        .and_then(|(operation, fields)| operation_result(operation, Arguments(fields)));
    let (status, fields) = match outcome {
        Ok(fields) => (0, fields),
        Err(Failure::Store(store::Error::Missing)) => {
            (2, message(store::Error::Missing.to_string()))
        }
        Err(Failure::Store(error)) => (1, message(error.to_string())),
        Err(Failure::Bridge(error)) => (1, message(error)),
    };
    config_wire::encode(status, fields).or_else(|error| config_wire::encode(1, message(error)))
}

fn snapshot(values: schema::Snapshot) -> Value {
    Value::Map(
        values
            .into_iter()
            .map(|(key, value)| (key, value.into()))
            .collect(),
    )
}

fn loaded(document: Document) -> Fields {
    Fields::from([
        ("source".into(), Value::String(document.source)),
        ("values".into(), snapshot(document.snapshot)),
        (
            "warning".into(),
            if document.warnings.is_empty() {
                Value::Null
            } else {
                Value::String(document.warnings.join(" "))
            },
        ),
    ])
}

fn operation_result(operation: u8, mut args: Arguments) -> Result<Fields, Failure> {
    Ok(match operation {
        1 => loaded(store::load(Path::new(&args.string("home")?))?),
        2 => {
            let home = args.string("home")?;
            let bundle = args.optional_string("bundle")?;
            let Value::Map(legacy) = args.required("legacy")? else {
                return Err("Expected legacy configuration values".into());
            };
            let legacy = legacy
                .into_iter()
                .map(|(key, value)| Ok((key, value.into_config()?)))
                .collect::<config_wire::WireResult<_>>()?;
            let initialized = store::initialize(Path::new(&home), bundle.as_deref(), legacy)?;
            let mut fields = loaded(initialized.document);
            fields.insert("created".into(), Value::Boolean(initialized.created));
            fields
        }
        3 => {
            let home = args.string("home")?;
            let key = args.string("key")?;
            let expected = args
                .optional("expected")
                .map(Value::into_config)
                .transpose()?;
            let value = args.required("value")?.into_config()?;
            loaded(store::edit(Path::new(&home), &key, expected, value)?)
        }
        4 => {
            let home = args.string("home")?;
            let checkpoint = args.string("checkpoint")?;
            let source = args.string("source")?;
            store::checkpoint(Path::new(&home), Path::new(&checkpoint), &source)?;
            Fields::new()
        }
        5 => {
            let home = args.string("home")?;
            let checkpoint = args.string("checkpoint")?;
            loaded(store::recover(Path::new(&home), Path::new(&checkpoint))?)
        }
        6 => {
            let key = args.string("key")?;
            let value = store::validate(&key, args.required("value")?.into_config()?)?;
            Fields::from([("value".into(), value.into())])
        }
        7 => Fields::from([("values".into(), snapshot(schema::defaults()))]),
        _ => return Err("Unknown configuration bridge operation".into()),
    })
}

struct Arguments(Fields);

impl Arguments {
    fn optional(&mut self, key: &str) -> Option<Value> {
        self.0.remove(key).filter(|value| *value != Value::Null)
    }

    fn required(&mut self, key: &str) -> config_wire::WireResult<Value> {
        self.optional(key)
            .ok_or("Missing configuration bridge argument")
    }

    fn optional_string(&mut self, key: &str) -> config_wire::WireResult<Option<String>> {
        match self.optional(key) {
            Some(Value::String(value)) => Ok(Some(value)),
            None => Ok(None),
            _ => Err("Invalid configuration bridge string"),
        }
    }

    fn string(&mut self, key: &str) -> config_wire::WireResult<String> {
        self.optional_string(key)?
            .ok_or("Missing configuration bridge string")
    }
}
