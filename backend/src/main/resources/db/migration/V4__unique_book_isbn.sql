-- Guard: one book per ISBN.
-- BookServiceImpl.checkDuplicateIsbn gives a friendly 409, but two requests creating
-- the same new ISBN at the same moment could both pass that check. This index makes
-- the database reject the second insert (DataIntegrityViolationException -> 409).
-- Books without an ISBN (NULL or empty string) are not restricted.

-- Existing duplicates would make the index creation fail. Keep the ISBN on the oldest
-- book and clear it on the newer copies (they keep every other field).
UPDATE books b
SET isbn = NULL
WHERE b.isbn IS NOT NULL
  AND b.isbn <> ''
  AND EXISTS (
      SELECT 1 FROM books older
      WHERE older.isbn = b.isbn
        AND older.id < b.id
  );

CREATE UNIQUE INDEX IF NOT EXISTS uk_books_isbn
    ON books (isbn)
    WHERE isbn IS NOT NULL AND isbn <> '';
