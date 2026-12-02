package dev.ventry.raschet;

import android.content.Context;
import android.content.SharedPreferences;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** SQLite-backed working directory; named preferences are legacy migration/QA adapters. */
public final class ClientDirectory {
    static final String ACTIVE=dev.ventry.raschet.presentation.BookFilterLabels.ACTIVE,
            FAVORITES=dev.ventry.raschet.presentation.BookFilterLabels.FAVORITES,
            ARCHIVE=dev.ventry.raschet.presentation.BookFilterLabels.ARCHIVE;
    private final SharedPreferences prefs;
    private final LedgerStore store;
    ClientDirectory(LedgerStore store){this.store=store;this.prefs=null;}
    ClientDirectory(Context context){
        this(context,"raschet_client_directory");
    }
    ClientDirectory(Context context,String storage){
        store=null;
        prefs=context.getSharedPreferences(storage,Context.MODE_PRIVATE);
    }
    private Set<String> ids(String key){
        if(store!=null)return ClientPreferencesSql.ids(store.getReadableDatabase(),key);
        return new HashSet<>(prefs.getStringSet(key,java.util.Collections.emptySet()));
    }
    private void set(String key,String id,boolean value){
        if(store!=null){ClientPreferencesSql.setFlag(store.getWritableDatabase(),id,key,value);return;}
        Set<String> items=ids(key);
        if(value)items.add(id);else items.remove(id);
        if(!prefs.edit().putStringSet(key,items).commit())
            throw new IllegalStateException("Не удалось сохранить настройку клиента.");
    }
    boolean favorite(String id){return store!=null?ClientPreferencesSql.record(store.getReadableDatabase(),id).getFavorite():prefs.getStringSet("favorites",java.util.Collections.emptySet()).contains(id);}
    void favorite(String id,boolean value){set("favorites",id,value);}
    boolean archived(String id,long balance){return balance==0&&archiveFlag(id);}
    boolean archiveFlag(String id){return store!=null?ClientPreferencesSql.record(store.getReadableDatabase(),id).getArchived():prefs.getStringSet("archived",java.util.Collections.emptySet()).contains(id);}
    void archive(String id,long balance,boolean value){
        if(value&&balance!=0)throw new IllegalArgumentException("Сначала погасите долг.");
        set("archived",id,value);
    }
    long debtLimit(String id){return store!=null?ClientPreferencesSql.record(store.getReadableDatabase(),id).getLimit():prefs.getLong("debt_limit:"+id,0L);}
    void setDebtLimit(String id,long cents){
        if(id==null||id.isEmpty()||cents<0||cents>LedgerStore.MAX_AMOUNT)
            throw new IllegalArgumentException("Неверный лимит задолженности.");
        if(store!=null){ClientPreferencesSql.setLimit(store.getWritableDatabase(),id,cents);return;}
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
        if(store!=null){FollowUpJournal.Record current=store.currentPlan(id);return current==null?null:current.plan();}
        String day=prefs.getString("follow_up_date:"+id,null);
        if(day==null)return null;
        try{return new FollowUp(java.time.LocalDate.parse(day),prefs.getString("follow_up_note:"+id,""),prefs.getLong("promise_amount:"+id,0L),prefs.getString("promise_anchor:"+id,""));}
        catch(java.time.format.DateTimeParseException invalid){return null;}
    }
    void setFollowUp(String id,java.time.LocalDate day,String note){setFollowUp(id,day,note,0L,"");}
    void setFollowUp(String id,java.time.LocalDate day,String note,long amount,String anchor){
        if(id==null||id.isEmpty()||note==null||note.length()>200)throw new IllegalArgumentException("Комментарий: до 200 знаков.");
        if(amount<0||amount>LedgerStore.MAX_AMOUNT||amount>0&&(day==null||anchor==null||anchor.isEmpty()))throw new IllegalArgumentException("Некорректное обещание оплаты.");
        if(store!=null)throw new IllegalStateException("Use ledger follow-up commands.");
        SharedPreferences.Editor editor=prefs.edit();
        if(day==null)editor.remove("follow_up_date:"+id).remove("follow_up_note:"+id);
        else editor.putString("follow_up_date:"+id,day.toString()).putString("follow_up_note:"+id,note.trim());
        if(day==null||amount==0)editor.remove("promise_amount:"+id).remove("promise_anchor:"+id);
        else editor.putLong("promise_amount:"+id,amount).putString("promise_anchor:"+id,anchor);
        if(!editor.commit())throw new IllegalStateException("Не удалось сохранить план возврата.");
    }
    void clearAfterRestore(){if(store!=null)throw new IllegalStateException("SQLite restore owns directory replacement.");prefs.edit().clear().apply();}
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
