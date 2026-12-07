// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

//! wloop errors (spec/ABI.md 2.5).

use crate::convert::Struct;
use crate::tv::category;
use std::fmt;

/// An error that crosses the boundary. Maps 1:1 to an ERROR TV.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Error {
    pub category: u16,
    pub code: u32,
    pub message: Option<String>,
    /// Structured detail (ErrorRecord.detail), e.g. a JSON STRUCT. Hosts expose it as the error's `detail`.
    pub detail: Option<Struct>,
}

impl Error {
    pub fn new(category: u16, code: u32, message: impl Into<String>) -> Self {
        Error { category, code, message: Some(message.into()), detail: None }
    }

    /// Error without a message (encoded as INLINE_SMALL).
    pub fn code_only(category: u16, code: u32) -> Self {
        Error { category, code, message: None, detail: None }
    }

    /// Attaches structured detail. An error with detail is always encoded as an ErrorRecord.
    pub fn with_detail(mut self, detail: Struct) -> Self {
        self.detail = Some(detail);
        self
    }

    /// Attaches a JSON document as detail.
    pub fn with_json_detail(self, json: impl Into<String>) -> Self {
        self.with_detail(Struct::json(json))
    }

    /// Guest application error.
    pub fn guest(code: u32, message: impl Into<String>) -> Self {
        Self::new(category::GUEST, code, message)
    }

    pub fn invalid_argument(message: impl Into<String>) -> Self {
        Self::new(category::INVALID_ARGUMENT, 0, message)
    }

    pub fn oom(message: impl Into<String>) -> Self {
        Self::new(category::OOM, 0, message)
    }

    pub fn category_name(&self) -> &'static str {
        match self.category {
            category::GUEST => "GUEST",
            category::HOST => "HOST",
            category::INVALID_ARGUMENT => "INVALID_ARGUMENT",
            category::CANCELLED => "CANCELLED",
            category::TIMEOUT => "TIMEOUT",
            category::OOM => "OOM",
            category::TRAP => "TRAP",
            category::DEADLOCK => "DEADLOCK",
            category::NOT_FOUND => "NOT_FOUND",
            _ => "UNKNOWN",
        }
    }
}

impl fmt::Display for Error {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "{}({})", self.category_name(), self.code)?;
        if let Some(m) = &self.message {
            write!(f, ": {m}")?;
        }
        Ok(())
    }
}

impl std::error::Error for Error {}

impl From<&str> for Error {
    fn from(s: &str) -> Self {
        Error::guest(0, s)
    }
}

impl From<String> for Error {
    fn from(s: String) -> Self {
        Error::guest(0, s)
    }
}
