use config_core::schema::ConfigValue;
use std::collections::BTreeMap;

pub const VERSION: u32 = 1;
pub const MAX_FRAME: usize = 1024 * 1024;
const MAX_DEPTH: usize = 32;

pub type Fields = BTreeMap<String, Value>;
pub(crate) type WireResult<T> = Result<T, &'static str>;

#[derive(Debug, PartialEq)]
pub enum Value {
    Null,
    Boolean(bool),
    Integer(i64),
    Float(f64),
    String(String),
    Array(Vec<Value>),
    Map(Fields),
}

impl Value {
    pub fn into_config(self) -> WireResult<ConfigValue> {
        Ok(match self {
            Self::Null => return Err("Missing setting value"),
            Self::Boolean(value) => ConfigValue::Boolean(value),
            Self::Integer(value) => ConfigValue::Integer(value),
            Self::Float(value) => ConfigValue::Float(value),
            Self::String(value) => ConfigValue::String(value),
            Self::Array(values) => ConfigValue::Array(
                values
                    .into_iter()
                    .map(Self::into_config)
                    .collect::<WireResult<_>>()?,
            ),
            Self::Map(values) => ConfigValue::Table(
                values
                    .into_iter()
                    .map(|(key, value)| Ok((key, value.into_config()?)))
                    .collect::<WireResult<_>>()?,
            ),
        })
    }
}

impl From<ConfigValue> for Value {
    fn from(value: ConfigValue) -> Self {
        match value {
            ConfigValue::Boolean(value) => Self::Boolean(value),
            ConfigValue::Integer(value) => Self::Integer(value),
            ConfigValue::Float(value) => Self::Float(value),
            ConfigValue::String(value) => Self::String(value),
            ConfigValue::Array(values) => Self::Array(values.into_iter().map(Self::from).collect()),
            ConfigValue::Table(values) => Self::Map(
                values
                    .into_iter()
                    .map(|(name, value)| (name, Self::from(value)))
                    .collect(),
            ),
        }
    }
}

pub fn decode(data: &[u8]) -> WireResult<(u8, Fields)> {
    if data.len() > MAX_FRAME {
        return Err("Configuration bridge request exceeds its size limit");
    }
    let mut reader = Reader(data);
    if u32::from_be_bytes(reader.fixed()?) != VERSION {
        return Err("Unsupported configuration bridge version");
    }
    let [operation] = reader.fixed()?;
    let Value::Map(fields) = reader.value(0)? else {
        return Err("Expected configuration bridge fields");
    };
    if !reader.0.is_empty() {
        return Err("Trailing configuration bridge data");
    }
    Ok((operation, fields))
}

pub fn encode(status: u8, fields: Fields) -> WireResult<Vec<u8>> {
    let mut output = Vec::new();
    output.extend(VERSION.to_be_bytes());
    output.push(status);
    write_value(&mut output, Value::Map(fields))?;
    if output.len() > MAX_FRAME {
        return Err("Configuration bridge response exceeds its size limit");
    }
    Ok(output)
}

struct Reader<'a>(&'a [u8]);

impl<'a> Reader<'a> {
    fn take(&mut self, length: usize) -> WireResult<&'a [u8]> {
        let (value, remaining) = self
            .0
            .split_at_checked(length)
            .ok_or("Truncated configuration bridge data")?;
        self.0 = remaining;
        Ok(value)
    }

    fn fixed<const N: usize>(&mut self) -> WireResult<[u8; N]> {
        self.take(N)?
            .try_into()
            .map_err(|_| "Truncated configuration bridge data")
    }

    fn size(&mut self, min_entry: usize) -> WireResult<usize> {
        let size = u32::from_be_bytes(self.fixed()?) as usize;
        if size > self.0.len() / min_entry {
            return Err("Invalid configuration bridge size");
        }
        Ok(size)
    }

    fn string(&mut self) -> WireResult<String> {
        let length = self.size(1)?;
        std::str::from_utf8(self.take(length)?)
            .map(str::to_owned)
            .map_err(|_| "Configuration bridge requires strict UTF-8")
    }

    fn value(&mut self, depth: usize) -> WireResult<Value> {
        if depth > MAX_DEPTH {
            return Err("Configuration bridge data is nested too deeply");
        }
        let [tag] = self.fixed()?;
        Ok(match tag {
            0 => Value::Null,
            1 => Value::Boolean(false),
            2 => Value::Boolean(true),
            3 => Value::Integer(i64::from_be_bytes(self.fixed()?)),
            4 => Value::Float(f64::from_be_bytes(self.fixed()?)),
            5 => Value::String(self.string()?),
            6 => {
                let length = self.size(1)?;
                let mut result = Vec::with_capacity(length.min(1024));
                for _ in 0..length {
                    result.push(self.value(depth + 1)?);
                }
                Value::Array(result)
            }
            7 => {
                let length = self.size(5)?;
                let mut result = Fields::new();
                for _ in 0..length {
                    if result
                        .insert(self.string()?, self.value(depth + 1)?)
                        .is_some()
                    {
                        return Err("Duplicate configuration bridge field");
                    }
                }
                Value::Map(result)
            }
            _ => return Err("Unknown configuration bridge value type"),
        })
    }
}

fn write_size(output: &mut Vec<u8>, length: usize) -> WireResult<()> {
    let length = u32::try_from(length).map_err(|_| "Configuration bridge value is too large")?;
    output.extend(length.to_be_bytes());
    Ok(())
}

fn write_string(output: &mut Vec<u8>, value: &str) -> WireResult<()> {
    write_size(output, value.len())?;
    output.extend(value.as_bytes());
    Ok(())
}

fn write_value(output: &mut Vec<u8>, value: Value) -> WireResult<()> {
    match value {
        Value::Null => output.push(0),
        Value::Boolean(value) => output.push(if value { 2 } else { 1 }),
        Value::Integer(value) => {
            output.push(3);
            output.extend(value.to_be_bytes());
        }
        Value::Float(value) => {
            output.push(4);
            output.extend(value.to_be_bytes());
        }
        Value::String(value) => {
            output.push(5);
            write_string(output, &value)?;
        }
        Value::Array(values) => {
            output.push(6);
            write_size(output, values.len())?;
            for value in values {
                write_value(output, value)?;
            }
        }
        Value::Map(fields) => {
            output.push(7);
            write_size(output, fields.len())?;
            for (name, value) in fields {
                write_string(output, &name)?;
                write_value(output, value)?;
            }
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn preserves_types_and_utf8_including_null_and_non_bmp_chars() {
        let original = || {
            Fields::from([
                ("nullable".into(), Value::Null),
                (
                    "values".into(),
                    Value::Array(vec![
                        Value::Boolean(false),
                        Value::Boolean(true),
                        Value::String("文🧑".into()),
                        Value::Integer(i64::MIN),
                        Value::Float(1.75),
                    ]),
                ),
            ])
        };
        assert_eq!(decode(&encode(1, original()).unwrap()), Ok((1, original())));
    }

    #[test]
    fn rejects_malformed_and_excessive_frames() {
        let empty = encode(1, Fields::new()).unwrap();
        assert!(decode(&empty[..empty.len() - 1]).is_err());
        assert!(decode(&[0xff; 10]).is_err());
        assert!(decode(&vec![0; MAX_FRAME + 1]).is_err());
        let malformed = encode(
            1,
            Fields::from([("text".into(), Value::String("x".into()))]),
        )
        .unwrap();
        let mut malformed = malformed;
        *malformed.last_mut().unwrap() = 0xff;
        assert!(decode(&malformed).is_err());
    }
}
