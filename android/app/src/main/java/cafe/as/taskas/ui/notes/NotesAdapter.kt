package cafe.`as`.taskas.ui.notes

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import cafe.`as`.taskas.R
import cafe.`as`.taskas.data.model.Note
import com.google.android.material.card.MaterialCardView

class NotesAdapter(
    private var items: List<Note> = emptyList(),
    private val onNoteDoubleTap: (Note) -> Unit
) : RecyclerView.Adapter<NotesAdapter.NoteViewHolder>() {

    fun submitList(list: List<Note>) {
        items = list
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): NoteViewHolder {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_note, parent, false)
        return NoteViewHolder(v)
    }

    override fun onBindViewHolder(holder: NoteViewHolder, position: Int) {
        holder.bind(items[position])
    }

    override fun getItemCount(): Int = items.size

    inner class NoteViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val card: MaterialCardView = itemView.findViewById(R.id.noteCard)
        private val tvTitle: TextView = itemView.findViewById(R.id.tvNoteTitle)
        private val tvPreview: TextView = itemView.findViewById(R.id.tvNotePreview)
        private val tvDate: TextView = itemView.findViewById(R.id.tvNoteDate)
        private val btnMenu: android.widget.ImageButton = itemView.findViewById(R.id.btnNoteMenu)

        fun bind(note: Note) {
            tvTitle.text = note.title.ifEmpty { "Без названия" }
            // Текст заметки приходит вместе с метаданными из SQLite.
            val text = note.text
            tvPreview.text = text.take(120).replace('\n', ' ')
            tvPreview.visibility = if (text.isBlank()) View.GONE else View.VISIBLE
            val dateMatch = Regex("(\\d{4})_(\\d{2})_(\\d{2})").find(note.id)
            tvDate.text = if (dateMatch != null) {
                val months = arrayOf("янв","фев","мар","апр","мая","июн","июл","авг","сен","окт","ноя","дек")
                "${dateMatch.groupValues[3].toInt()} ${months[dateMatch.groupValues[2].toInt() - 1]} ${dateMatch.groupValues[1]}"
            } else ""
            btnMenu.setOnClickListener { onNoteDoubleTap(note) }

            val gestureDetector = android.view.GestureDetector(
                itemView.context,
                object : android.view.GestureDetector.SimpleOnGestureListener() {
                    override fun onDoubleTap(e: android.view.MotionEvent): Boolean {
                        onNoteDoubleTap(note)
                        return true
                    }
                }
            )
            itemView.setOnTouchListener { _, event -> gestureDetector.onTouchEvent(event); false }
            itemView.isClickable = true
            itemView.isFocusable = true
        }
    }
}