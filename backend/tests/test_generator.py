from app.rag.generator import _format_answer


def test_format_answer_extracts_text_blocks_from_list_content():
    content = [
        {"type": "text", "text": "**Your battery percentage is 98 percent.**"},
        {"type": "image", "data": "ignored"},
        {"type": "text", "text": "The reading is from the vehicle snapshot."},
    ]

    assert _format_answer(content) == (
        "Your battery percentage is 98 percent.\n"
        "The reading is from the vehicle snapshot."
    )


def test_format_answer_keeps_string_content_compatible():
    assert _format_answer("**Battery** is 98 percent.") == "Battery is 98 percent."