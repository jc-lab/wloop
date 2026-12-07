// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

package wloop

import (
	"context"
	"errors"
	"fmt"
)

// Category is the classification of an ERROR TV (spec/ABI.md 2.5).
type Category uint16

const (
	CategoryGuest           Category = 0
	CategoryHost            Category = 1
	CategoryInvalidArgument Category = 2
	CategoryCancelled       Category = 3
	CategoryTimeout         Category = 4
	CategoryOOM             Category = 5
	CategoryTrap            Category = 6
	CategoryDeadlock        Category = 7
	CategoryNotFound        Category = 8
)

var categoryNames = [...]string{"GUEST", "HOST", "INVALID_ARGUMENT", "CANCELLED", "TIMEOUT", "OOM", "TRAP", "DEADLOCK", "NOT_FOUND"}

func (c Category) String() string {
	if int(c) < len(categoryNames) {
		return categoryNames[c]
	}
	return fmt.Sprintf("UNKNOWN(%d)", uint16(c))
}

// Error is an error that crosses the boundary, mapping 1:1 to an ERROR TV.
//
// Can be compared by category, e.g. errors.Is(err, wloop.ErrTimeout).
type Error struct {
	Category Category
	Code     uint32
	// If Message is empty and Detail is nil, it is sent as an inline ERROR that uses no memory.
	Message string
	// Detail is structured detail (ErrorRecord.detail). Decoded like any other value (a JSON STRUCT is a Struct);
	// when sent, it is encoded like any other value too (maps and structs become a JSON STRUCT).
	Detail any
	// Cause is the Host-side cause (not transmitted).
	Cause error
}

func (e *Error) Error() string {
	if e.Message == "" {
		return fmt.Sprintf("%s(%d)", e.Category, e.Code)
	}
	return e.Message
}

func (e *Error) Unwrap() error { return e.Cause }

// Is compares only the category when target is an *Error with empty Code and Message.
func (e *Error) Is(target error) bool {
	t, ok := target.(*Error)
	if !ok {
		return false
	}
	if t.Code == 0 && t.Message == "" {
		return e.Category == t.Category
	}
	return e.Category == t.Category && e.Code == t.Code && e.Message == t.Message
}

// Values for category comparison (errors.Is).
var (
	ErrGuest           = &Error{Category: CategoryGuest}
	ErrHost            = &Error{Category: CategoryHost}
	ErrInvalidArgument = &Error{Category: CategoryInvalidArgument}
	ErrCancelled       = &Error{Category: CategoryCancelled}
	ErrTimeout         = &Error{Category: CategoryTimeout}
	ErrOOM             = &Error{Category: CategoryOOM}
	ErrTrap            = &Error{Category: CategoryTrap}
	ErrDeadlock        = &Error{Category: CategoryDeadlock}
	ErrNotFound        = &Error{Category: CategoryNotFound}
)

// NewError creates an error with a message.
func NewError(c Category, code uint32, format string, args ...any) *Error {
	return &Error{Category: c, Code: code, Message: fmt.Sprintf(format, args...)}
}

func invalidArg(format string, args ...any) *Error {
	return NewError(CategoryInvalidArgument, 0, format, args...)
}

// asWireError turns any error into an *Error to send to the Guest. context errors become CANCELLED/TIMEOUT.
func asWireError(err error) *Error {
	var we *Error
	if errors.As(err, &we) {
		return we
	}
	switch {
	case errors.Is(err, context.DeadlineExceeded):
		return &Error{Category: CategoryTimeout, Message: err.Error(), Cause: err}
	case errors.Is(err, context.Canceled):
		return &Error{Category: CategoryCancelled, Message: err.Error(), Cause: err}
	}
	return &Error{Category: CategoryHost, Message: err.Error(), Cause: err}
}

// ctxError is the error for when the caller's context has ended.
func ctxError(ctx context.Context) *Error {
	err := context.Cause(ctx)
	c := CategoryCancelled
	if errors.Is(ctx.Err(), context.DeadlineExceeded) {
		c = CategoryTimeout
	}
	return &Error{Category: c, Message: err.Error(), Cause: err}
}
