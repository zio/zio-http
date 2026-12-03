$version: "2"

namespace example.bookstore

service Bookstore {
    version: "2026-12-01"
    operations: [GetBook, SearchBooks, CreateBook]
}

@documentation("Returns the book with the given ID.")
@http(method: "GET", uri: "/books/{id}")
operation GetBook {
    input: GetBookInput
    output: Book
    errors: [BookNotFound]
}

@documentation("Returns the books written by the given author.")
@http(method: "GET", uri: "/books")
operation SearchBooks {
    input: SearchBooksInput
    output: BookList
}

@documentation("Adds a book to the catalog.")
@http(method: "POST", uri: "/books", code: 201)
operation CreateBook {
    input: CreateBookInput
    output: Book
}

structure GetBookInput {
    @required
    @httpLabel
    id: String
}

structure SearchBooksInput {
    @required
    @httpQuery("author")
    author: String
}

structure CreateBookInput {
    @required
    title: String

    @required
    author: String

    published_year: Integer
}

structure Book {
    @required
    id: String

    @required
    title: String

    @required
    author: String

    published_year: Integer
}

list Books {
    member: Book
}

structure BookList {
    @required
    books: Books
}

@error("client")
@httpError(404)
structure BookNotFound {
    @required
    message: String
}
