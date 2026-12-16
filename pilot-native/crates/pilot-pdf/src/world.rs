use std::sync::OnceLock;

use typst::diag::{FileError, FileResult};
use typst::foundations::{Bytes, Datetime, Duration};
use typst::syntax::{FileId, RootedPath, Source, VirtualPath, VirtualRoot};
use typst::text::{Font, FontBook};
use typst::utils::LazyHash;
use typst::{Library, LibraryExt, World};

use crate::fonts::ResolvedFonts;

static STANDARD_LIBRARY: OnceLock<LazyHash<Library>> = OnceLock::new();

/// Sandboxed in-memory Typst World: only exposes the synthesized `/main.typ` source
/// and strictly denies all external filesystem access (`FileError::AccessDenied`).
pub struct SandboxedWorld {
    main_id: FileId,
    source: Source,
    book: LazyHash<FontBook>,
    fonts: Vec<Font>,
}

impl SandboxedWorld {
    pub fn new(typst_source: String, resolved: ResolvedFonts) -> Self {
        let vpath = VirtualPath::new("main.typ").expect("static main.typ virtual path is valid");
        let main_id = FileId::new(RootedPath::new(VirtualRoot::Project, vpath));
        let source = Source::new(main_id, typst_source);
        Self {
            main_id,
            source,
            book: LazyHash::new(resolved.book),
            fonts: resolved.fonts,
        }
    }
}

impl World for SandboxedWorld {
    fn library(&self) -> &LazyHash<Library> {
        STANDARD_LIBRARY.get_or_init(|| LazyHash::new(Library::default()))
    }

    fn book(&self) -> &LazyHash<FontBook> {
        &self.book
    }

    fn main(&self) -> FileId {
        self.main_id
    }

    fn source(&self, id: FileId) -> FileResult<Source> {
        if id == self.main_id {
            Ok(self.source.clone())
        } else {
            Err(FileError::AccessDenied)
        }
    }

    fn file(&self, _id: FileId) -> FileResult<Bytes> {
        Err(FileError::AccessDenied)
    }

    fn font(&self, index: usize) -> Option<Font> {
        self.fonts.get(index).cloned()
    }

    fn today(&self, _offset: Option<Duration>) -> Option<Datetime> {
        None
    }
}
