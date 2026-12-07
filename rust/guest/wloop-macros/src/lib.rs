// SPDX-License-Identifier: Apache-2.0
// Copyright (c) 2026 JC-Lab

//! wloop procedural macros.
//!
//! - `#[wloop::export]` / `#[wloop::export(name = "...")]`: exports a function over the `(i64 × n) -> i64` TV ABI.
//!   For an `async fn`, returns PROMISE_G while pending.
//! - `#[wloop::import(module = "...")]`: turns function declarations in an `extern` block into Host import call functions.
//!   If declared as `async fn`, the Host may return PROMISE_H, and the result is awaited as a future.

use proc_macro::TokenStream;
use proc_macro2::{Span, TokenStream as TokenStream2};
use quote::{format_ident, quote};
use syn::parse::{Parse, ParseStream};
use syn::punctuated::Punctuated;
use syn::{
    parse_macro_input, Error, FnArg, ForeignItem, ItemFn, ItemForeignMod, LitStr, Meta, Pat, ReturnType, Token, Type,
};

/// spec/ABI.md section 4: user functions take at most 16 arguments.
const MAX_ARGS: usize = 16;

struct Args {
    name: Option<LitStr>,
    module: Option<LitStr>,
}

impl Parse for Args {
    fn parse(input: ParseStream) -> syn::Result<Self> {
        let mut out = Args { name: None, module: None };
        let metas = Punctuated::<Meta, Token![,]>::parse_terminated(input)?;
        for m in metas {
            let Meta::NameValue(nv) = &m else {
                return Err(Error::new_spanned(m, "expected `key = \"value\"`"));
            };
            let lit = match &nv.value {
                syn::Expr::Lit(syn::ExprLit { lit: syn::Lit::Str(s), .. }) => s.clone(),
                other => return Err(Error::new_spanned(other, "expected a string literal")),
            };
            if nv.path.is_ident("name") {
                out.name = Some(lit);
            } else if nv.path.is_ident("module") {
                out.module = Some(lit);
            } else {
                return Err(Error::new_spanned(&nv.path, "unknown option (expected `name` or `module`)"));
            }
        }
        Ok(out)
    }
}

fn arg_name(pat: &Pat, i: usize) -> (syn::Ident, String) {
    match pat {
        Pat::Ident(pi) => (pi.ident.clone(), pi.ident.to_string()),
        _ => (format_ident!("__wloop_p{}", i), format!("#{i}")),
    }
}

#[proc_macro_attribute]
pub fn export(attr: TokenStream, item: TokenStream) -> TokenStream {
    let args = parse_macro_input!(attr as Args);
    let func = parse_macro_input!(item as ItemFn);
    match expand_export(args, func) {
        Ok(ts) => ts.into(),
        Err(e) => e.to_compile_error().into(),
    }
}

fn expand_export(args: Args, func: ItemFn) -> syn::Result<TokenStream2> {
    if let Some(m) = &args.module {
        return Err(Error::new_spanned(m, "`module` is only valid for #[wloop::import]"));
    }
    let sig = &func.sig;
    let is_async = sig.asyncness.is_some();
    if !sig.generics.params.is_empty() {
        return Err(Error::new_spanned(&sig.generics, "exported functions cannot be generic"));
    }
    if sig.inputs.len() > MAX_ARGS {
        return Err(Error::new_spanned(&sig.inputs, format!("at most {MAX_ARGS} arguments are allowed")));
    }

    let ident = &sig.ident;
    let export_name = args.name.map(|n| n.value()).unwrap_or_else(|| ident.to_string());
    if export_name.starts_with("wloop_") {
        return Err(Error::new_spanned(ident, "export names starting with `wloop_` are reserved"));
    }

    let mut raws = Vec::new();
    let mut decode = Vec::new();
    let mut unwrap = Vec::new();
    let mut call_args = Vec::new();
    for (i, input) in sig.inputs.iter().enumerate() {
        let FnArg::Typed(pt) = input else {
            return Err(Error::new_spanned(input, "exported functions cannot take `self`"));
        };
        if let Type::Reference(r) = &*pt.ty {
            return Err(Error::new_spanned(r, "exported functions take owned arguments (e.g. `String` instead of `&str`)"));
        }
        let ty = &pt.ty;
        let raw = format_ident!("__wloop_w{}", i);
        let res = format_ident!("__wloop_r{}", i);
        let val = format_ident!("__wloop_a{}", i);
        let (_, name) = arg_name(&pt.pat, i);
        decode.push(quote! {
            let #res = <#ty as ::wloop::FromTv>::from_tv(::wloop::Tv::from_raw(#raw));
        });
        unwrap.push(quote! {
            let #val = match #res {
                ::core::result::Result::Ok(v) => v,
                ::core::result::Result::Err(e) => return ::wloop::__private::arg_error(#i, #name, e),
            };
        });
        raws.push(raw);
        call_args.push(val);
    }

    let wrapper = format_ident!("__wloop_export_{}", ident);
    let body = if is_async {
        // spec 6.2: poll once immediately, and return PROMISE_G if not finished.
        quote! {
            ::wloop::rt::spawn_export(async move {
                ::wloop::IntoTv::into_tv(#ident(#(#call_args),*).await)
            })
        }
    } else {
        quote! { ::wloop::IntoTv::into_tv(#ident(#(#call_args),*)).to_raw() }
    };
    Ok(quote! {
        #func

        #[doc(hidden)]
        #[allow(non_snake_case)]
        #[unsafe(export_name = #export_name)]
        pub extern "C" fn #wrapper(#(#raws: i64),*) -> i64 {
            // decode all arguments first: so the remaining OWNED arguments are freed even if one fails.
            #(#decode)*
            #(#unwrap)*
            #body
        }
    })
}

#[proc_macro_attribute]
pub fn import(attr: TokenStream, item: TokenStream) -> TokenStream {
    let args = parse_macro_input!(attr as Args);
    let block = parse_macro_input!(item as ItemForeignMod);
    match expand_import(args, block) {
        Ok(ts) => ts.into(),
        Err(e) => e.to_compile_error().into(),
    }
}

fn expand_import(args: Args, block: ItemForeignMod) -> syn::Result<TokenStream2> {
    let Some(module) = args.module else {
        return Err(Error::new(Span::call_site(), "missing `module = \"...\"`"));
    };
    if let Some(n) = &args.name {
        return Err(Error::new_spanned(n, "`name` is set per function with #[link_name = \"...\"]"));
    }
    let module_str = module.value();
    if module_str == "wloop" {
        return Err(Error::new_spanned(&module, "module `wloop` is reserved for the runtime"));
    }

    let mut out = TokenStream2::new();
    for item in &block.items {
        let ForeignItem::Fn(f) = item else {
            return Err(Error::new_spanned(item, "only functions are allowed in a #[wloop::import] block"));
        };
        let sig = &f.sig;
        if sig.inputs.len() > MAX_ARGS {
            return Err(Error::new_spanned(&sig.inputs, format!("at most {MAX_ARGS} arguments are allowed")));
        }
        let is_async = sig.asyncness.is_some();
        if sig.variadic.is_some() || !sig.generics.params.is_empty() {
            return Err(Error::new_spanned(sig, "imported functions cannot be variadic or generic"));
        }

        let mut import_name = sig.ident.to_string();
        let mut attrs = Vec::new();
        for a in &f.attrs {
            if a.path().is_ident("link_name") {
                if let Meta::NameValue(nv) = &a.meta
                    && let syn::Expr::Lit(syn::ExprLit { lit: syn::Lit::Str(s), .. }) = &nv.value
                {
                    import_name = s.value();
                    continue;
                }
                return Err(Error::new_spanned(a, "expected #[link_name = \"...\"]"));
            }
            attrs.push(a);
        }

        let vis = &f.vis;
        let ident = &sig.ident;
        let ret: TokenStream2 = match &sig.output {
            ReturnType::Default => quote!(()),
            ReturnType::Type(_, t) => quote!(#t),
        };

        let mut params = Vec::new();
        let mut borrows = Vec::new();
        let mut raws = Vec::new();
        let mut raw_params = Vec::new();
        let mut stub_params = Vec::new();
        for (i, input) in sig.inputs.iter().enumerate() {
            let FnArg::Typed(pt) = input else { unreachable!("foreign functions have no receiver") };
            let (pname, _) = arg_name(&pt.pat, i);
            let ty = &pt.ty;
            let b = format_ident!("__wloop_b{}", i);
            let rp = format_ident!("a{}", i);
            params.push(quote!(#pname: #ty));
            borrows.push(quote!(let #b = ::wloop::AsTv::as_tv(&#pname);));
            raws.push(quote!(#b.raw()));
            raw_params.push(quote!(#rp: i64));
            let sp = format_ident!("_a{}", i);
            stub_params.push(quote!(#sp: i64));
        }

        let raw_mod = format_ident!("__wloop_import_{}", ident);
        let stub_msg = format!("wloop import `{module_str}.{import_name}` is only available on wasm32 targets");
        out.extend(quote! {
            #[doc(hidden)]
            #[allow(non_snake_case)]
            #[cfg(target_arch = "wasm32")]
            mod #raw_mod {
                #[link(wasm_import_module = #module_str)]
                unsafe extern "C" {
                    #[link_name = #import_name]
                    pub fn call(#(#raw_params),*) -> i64;
                }
            }

            // Native builds (e.g. `cargo test` on the host machine) have no Host to link against: the import
            // panics when called instead of leaving an undefined symbol that breaks linking.
            #[doc(hidden)]
            #[allow(non_snake_case)]
            #[cfg(not(target_arch = "wasm32"))]
            mod #raw_mod {
                pub unsafe fn call(#(#stub_params),*) -> i64 {
                    panic!(#stub_msg)
                }
            }

        });
        if is_async {
            // make the call now (borrowed arguments are only valid in here), and await the result as a 'static future.
            out.extend(quote! {
                #(#attrs)*
                #vis fn #ident(#(#params),*) -> impl ::core::future::Future<Output = #ret> + 'static + use<> {
                    #(#borrows)*
                    let __wloop_ret = unsafe { #raw_mod::call(#(#raws),*) };
                    ::wloop::__private::import_async::<#ret>(__wloop_ret, #module_str, #import_name)
                }
            });
        } else {
            out.extend(quote! {
                #(#attrs)*
                #vis fn #ident(#(#params),*) -> #ret {
                    #(#borrows)*
                    let __wloop_ret = unsafe { #raw_mod::call(#(#raws),*) };
                    ::wloop::__private::import_result::<#ret>(__wloop_ret, #module_str, #import_name)
                }
            });
        }
    }
    Ok(out)
}
