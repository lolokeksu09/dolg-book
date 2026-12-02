package dev.ventry.raschet;

import android.content.Context;
import android.content.SharedPreferences;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Legacy preference reader for migration, or a portable SQLite-backed directory for the live book. */
public final class ClientDirectory {
    static final String ACTIVE=dev.ventry.raschet.presentation.BookFilterLabels.ACTIVE,
            FAVORITES=dev.ventry.raschet.presentation.BookFilterLabels.FAVORITES,
            ARCHIVE=dev.ventry.raschet.presentation.BookFilterLabels.ARCHIVE;
    private final SharedPreferences prefs;
    private final LedgerStore book;
    private Map<String,ClientDirectorySql.Record> portable;
    ClientDirectory(Context context){
        this(context,"raschet_client_directory");
    }
    ClientDirectory(Context context,String storage){
        prefs=context.getSharedPreferences(storage,Context.MODE_PRIVATE);
        book=null;
    }
    ClientDirectory(LedgerStore book){
        this.book=book;
        prefs=null;
    }
    private ClientDirectory(Map<String,ClientDirectorySql.Record> snapshot){
        prefs=null;book=null;portable=snapshot;
    }
    /** One query for each background projection, not one query per client. */
    static ClientDirectory snapshot(Context context){
        try(LedgerStore store=new LedgerStore(context)){
            return new ClientDirectory(ClientDirectorySql.readMap(store.getReadableDatabase()));
        }
    }
    void invalidate(){if(book!=null)portable=null;}
    private Map<String,ClientDirectorySql.Record> records(){
        if(portable==null)portable=ClientDirectorySql.readMap(book.getReadableDatabase());
        return portable;
    }
    private LedgerStore writable(){
        if(book==null)throw new IllegalStateException("Доступна только копия настроек клиента.");
        return book;
    }
    private Set<String> ids(String key){
        if(prefs!=null)return new HashSet<>(prefs.getStringSet(key,java.util.Collections.emptySet()));
        Set<String> result=new HashSet<>();
        for(ClientDirectorySql.Record row:records().values())
            if("favorites".equals(key)?row.getFavorite():row.getArchived())result.add(row.getClientId());
        return result;
    }
    private void set(String key,String id,boolean value){
        Set<String> items=ids(key);
        if(value)items.add(id);else items.remove(id);
        if(!prefs.edit().putStringSet(key,items).commit())
            throw new IllegalStateException("Не удалось сохранить настройку клиента.");
    }
    boolean favorite(String id){
        if(prefs!=null)return prefs.getStringSet("favorites",java.util.Collections.emptySet()).contains(id);
        ClientDirectorySql.Record row=records().get(id);
        return row!=null&&row.getFavorite();
    }
    void favorite(String id,boolean value){
        if(prefs!=null)set("favorites",id,value);
        else{ClientDirectorySql.setFavorite(writable().getWritableDatabase(),id,value);invalidate();}
    }
    boolean archived(String id,long balance){
        if(balance!=0)return false;
        if(prefs!=null)return prefs.getStringSet("archived",java.util.Collections.emptySet()).contains(id);
        ClientDirectorySql.Record row=records().get(id);
        return row!=null&&row.getArchived();
    }
    void archive(String id,long balance,boolean value){
        if(value&&balance!=0)throw new IllegalArgumentException("Сначала погасите долг.");
        if(prefs!=null)set("archived",id,value);
        else{ClientDirectorySql.setArchived(writable().getWritableDatabase(),id,value);invalidate();}
    }
    long debtLimit(String id){
        if(prefs!=null)return prefs.getLong("debt_limit:"+id,0L);
        ClientDirectorySql.Record row=records().get(id);
        return row==null?0L:row.getDebtLimit();
    }
    void setDebtLimit(String id,long cents){
        if(id==null||id.isEmpty()||cents<0||cents>LedgerStore.MAX_AMOUNT)
            throw new IllegalArgumentException("Неверный лимит задолженности.");
        if(prefs==null){
            ClientDirectorySql.setDebtLimit(writable().getWritableDatabase(),id,cents);
            invalidate();
            return;
        }
        SharedPreferences.Editor editor=prefs.edit();
        if(cents==0)editor.remove("debt_limit:"+id);else editor.putLong("debt_limit:"+id,cents);
        if(!editor.commit())throw new IllegalStateException("Не удалось сохранить лимит.");
    }
    static final class FollowUp{
        final java.time.LocalDate date;
        final String note,anchor;
        final long amount;
        FollowUp(java.time.LocalDate date,String note){this(date,note,0L,"");}
        FollowUp(java.time.LocalDate date,String note,long amount,String anchor){this.date=date;this.note=note;this.amount=amount;this.anchor=anchor;}
    }
    FollowUp followUp(String id){
        // Production plans come from FollowUpJournal in the book snapshot.
        if(prefs==null)return null;
        String day=prefs.getString("follow_up_date:"+id,null);
        if(day==null)return null;
        try{return new FollowUp(java.time.LocalDate.parse(day),prefs.getString("follow_up_note:"+id,""),prefs.getLong("promise_amount:"+id,0L),prefs.getString("promise_anchor:"+id,""));}
        catch(java.time.format.DateTimeParseException invalid){return null;}
    }
    void setFollowUp(String id,java.time.LocalDate day,String note){setFollowUp(id,day,note,0L,"");}
    void setFollowUp(String id,java.time.LocalDate day,String note,long amount,String anchor){
        if(prefs==null)throw new IllegalStateException("Планы сохраняются в журнале книги.");
        if(id==null||id.isEmpty()||note==null||note.length()>200)throw new IllegalArgumentException("Комментарий: до 200 знаков.");
        if(amount<0||amount>LedgerStore.MAX_AMOUNT||amount>0&&(day==null||anchor==null||anchor.isEmpty()))throw new IllegalArgumentException("Некорректное обещание оплаты.");
        SharedPreferences.Editor editor=prefs.edit();
        if(day==null)editor.remove("follow_up_date:"+id).remove("follow_up_note:"+id);
        else editor.putString("follow_up_date:"+id,day.toString()).putString("follow_up_note:"+id,note.trim());
        if(day==null||amount==0)editor.remove("promise_amount:"+id).remove("promise_anchor:"+id);
        else editor.putLong("promise_amount:"+id,amount).putString("promise_anchor:"+id,anchor);
        if(!editor.commit())throw new IllegalStateException("Не удалось сохранить план возврата.");
    }
    void clearAfterRestore(){if(prefs==null)throw new IllegalStateException("Настройки восстанавливаются вместе с книгой.");prefs.edit().clear().apply();}
    List<CollectionsInsights.CustomerStatus> select(List<CollectionsInsights.CustomerStatus> source,String scope){
        Set<String> archived=ids("archived"),favorites=ids("favorites");
        List<CollectionsInsights.CustomerStatus> result=new ArrayList<>();
        for(CollectionsInsights.CustomerStatus item:source){
            boolean hidden=item.balance==0&&archived.contains(item.client.id);
            if(ARCHIVE.equals(scope)?hidden:!hidden&&(!FAVORITES.equals(scope)||favorites.contains(item.client.id)))
                result.add(item);
        }
        return result;
    }
}
